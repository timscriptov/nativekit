@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.apple

import com.mcal.capture.*
import kotlinx.cinterop.*
import platform.posix.*

// ino_t has different widths across Apple targets. Read it only in leaf code and
// expose a stable unsigned value to the shared file-ownership checks.
internal expect fun captureOutputInode(info: COpaquePointer): ULong

/** A private sibling directory gives AVAssetWriter a nonexistent path. The destination is never
 * opened with truncation: link() publishes atomically only if no destination exists. Cleanup
 * compares device/inode and never removes a replaced file or directory.
 */
internal class AppleCaptureOutput(private val destination: String, extension: String) : AutoCloseable {
    private data class Identity(val device: Long, val inode: ULong)
    private val directory: String
    private val directoryFd: Int
    private val directoryIdentity: Identity
    val writerPath: String
    private var fileFd = -1
    private var fileIdentity: Identity? = null
    private var closed = false
    private var published = false
    init {
        require(destination.startsWith('/') && '\u0000' !in destination)
        val parent=destination.substringBeforeLast('/')
        val template=("$parent/.nativekit-capture-XXXXXX\u0000").encodeToByteArray()
        directory=template.usePinned { checkNotNull(mkdtemp(it.addressOf(0))) { "Cannot reserve capture output directory ($errno)" }.toKString() }
        directoryFd=open(directory,O_RDONLY or O_DIRECTORY or O_NOFOLLOW)
        if(directoryFd<0){rmdir(directory);throw CaptureFailure("open capture output directory",errno)}
        try {directoryIdentity=identity(directoryFd)}catch(error:Throwable){close(directoryFd);rmdir(directory);throw error}
        writerPath="$directory/recording.$extension"
    }
    private fun identity(fd:Int,regularFile:Boolean=false):Identity=memScoped {
        val value=alloc<stat>();if(fstat(fd,value.ptr)!=0)throw CaptureFailure("stat capture output",errno)
        if(regularFile&&(value.st_mode.toUInt() and S_IFMT.toUInt())!=S_IFREG.toUInt())throw CaptureException(CaptureErrorCode.Configuration,"Capture writer output is not a regular file")
        Identity(value.st_dev.toLong(),captureOutputInode(value.ptr.reinterpret()))
    }
    private fun current(path:String):Identity?=memScoped {
        val value=alloc<stat>();if(lstat(path,value.ptr)!=0)return@memScoped null
        Identity(value.st_dev.toLong(),captureOutputInode(value.ptr.reinterpret()))
    }
    fun writerStarted(required:Boolean=true) {
        check(!closed && fileFd<0)
        val descriptor=open(writerPath,O_RDWR or O_NOFOLLOW or O_NONBLOCK)
        if(descriptor<0){if(!required&&errno==ENOENT)return;throw CaptureFailure("open writer output",errno)}
        try {fileIdentity=identity(descriptor,regularFile=true);fileFd=descriptor}
        catch(error:Throwable){close(descriptor);throw error}
    }
    fun ownsWriterPath():Boolean = fileIdentity!=null&&current(writerPath)==fileIdentity
    fun publish() {
        check(!closed && !published && fileFd>=0)
        if(fsync(fileFd)!=0)throw CaptureFailure("flush capture output",errno)
        val own=checkNotNull(fileIdentity)
        check(current(writerPath)==own) { "Recording temporary file was replaced" }
        if(link(writerPath,destination)!=0)throw CaptureFailure("publish new capture output",errno)
        check(current(destination)==own) { "Recording destination changed during publication" }
        published=true
        // The valid final recording survives later cancellation or preview reopen failures.
        close()
    }
    override fun close() {
        if(closed)return
        closed=true
        try {
            if(fileIdentity!=null&&current(writerPath)==fileIdentity)unlink(writerPath)
        } finally {
            if(fileFd>=0){close(fileFd);fileFd=-1}
            if(current(directory)==directoryIdentity)rmdir(directory)
            close(directoryFd)
        }
    }
}
