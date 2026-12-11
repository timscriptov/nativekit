@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.io

import kotlinx.cinterop.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import platform.posix.*
import kotlin.random.Random

// ino_t is not a common-width type across all Apple targets. Only leaf-target
// code reads it; this boundary exposes a stable Kotlin value to shared code.
internal expect fun unixInode(info: COpaquePointer): ULong

// Kotlin/Native's POSIX bindings expose struct flock, but omit the function on
// some Unix targets. Resolve the system ABI without adding a consumer CInterop.
private val unixFlock: CPointer<CFunction<(Int, Int) -> Int>> by lazy {
    val process=dlopen(null, RTLD_NOW) ?: throw IoException("System file locking is unavailable")
    try {
        // libc remains a process dependency after this temporary lookup handle closes.
        dlsym(process, "flock")?.reinterpret()
            ?: throw IoException("System file locking is unavailable")
    } finally { dlclose(process) }
}

internal actual suspend fun nativeExclusiveLease(path: String): IoResource {
    var descriptor = -1
    try {
        withContext(Dispatchers.IO) {
            descriptor = open(path, O_CREAT or O_RDWR or O_CLOEXEC or O_NOFOLLOW, 0x180)
            if (descriptor < 0) throw fileError("Open namespace lock")
            memScoped { val info = alloc<stat>(); if (fstat(descriptor, info.ptr) != 0 || info.st_mode.toInt() and S_IFMT.toInt() != S_IFREG.toInt()) throw IoException("Namespace lock is not a regular file") }
        }
        while (true) {
            currentCoroutineContext().ensureActive()
            val acquired = withContext(Dispatchers.IO) {
                if (unixFlock(descriptor, LOCK_EX or LOCK_NB) == 0) true
                else if (errno == EWOULDBLOCK || errno == EAGAIN || errno == EINTR) false
                else throw fileError("Lock namespace")
            }
            if (acquired) break
            delay(10)
        }
        val owned = descriptor; descriptor = -1
        return object : IoResource {
            private val lock = Mutex(); private var handle = owned
            override suspend fun close() { withContext(NonCancellable + Dispatchers.IO) { lock.withLock {
                val value = handle; handle = -1
                if (value >= 0 && close(value) != 0) throw fileError("Close namespace lock")
            } } }
        }
    } catch (error: Throwable) {
        withContext(NonCancellable + Dispatchers.IO) { if (descriptor >= 0) { close(descriptor); descriptor = -1 } }
        throw error
    }
}

internal actual suspend fun nativeAtomicWrite(path: String, bytes: ByteArray) {
    var descriptor = -1; var temporary: String? = null; var device = 0uL; var inode = 0uL
    try {
        withContext(Dispatchers.IO) {
            memScoped {
                repeat(32) {
                    if(descriptor>=0)return@repeat
                    val candidate="$path.nativekit-${Random.nextLong().toULong().toString(16).padStart(16,'0')}"
                    val opened=open(candidate,O_CREAT or O_EXCL or O_WRONLY or O_CLOEXEC or O_NOFOLLOW,0x180)
                    if(opened>=0){descriptor=opened;temporary=candidate}
                    else if(errno!=EEXIST)throw fileError("Create atomic temporary file")
                }
                if(descriptor<0)throw IoException("Unable to reserve atomic temporary file")
                val info = alloc<stat>(); if (fstat(descriptor, info.ptr) != 0) throw fileError("Identify atomic temporary file")
                device = info.st_dev.toULong(); inode = unixInode(info.ptr.reinterpret())
            }
            var done = 0
            while (done < bytes.size) {
                currentCoroutineContext().ensureActive()
                val count = bytes.usePinned { write(descriptor, it.addressOf(done), minOf(bytes.size-done, 64*1024).convert()) }
                if (count > 0) done += count.toInt()
                else if (count < 0 && errno == EINTR) continue
                else throw fileError("Write atomic temporary file")
            }
            if (fsync(descriptor) != 0) throw fileError("Sync atomic temporary file")
        }
        currentCoroutineContext().ensureActive()
        withContext(NonCancellable + Dispatchers.IO) {
            memScoped {
                val current = alloc<stat>(); val name = checkNotNull(temporary)
                if (lstat(name, current.ptr) != 0 || current.st_dev.toULong() != device || unixInode(current.ptr.reinterpret()) != inode) throw IoException("Atomic temporary file was replaced")
                if (rename(name, path) != 0) throw fileError("Publish atomic file")
                temporary = null
                val directory = open(path.substringBeforeLast('/', "."), O_RDONLY or O_CLOEXEC)
                if (directory < 0) throw fileError("Open atomic parent directory")
                try { if (fsync(directory) != 0) throw fileError("Sync atomic parent directory") }
                finally { close(directory) }
            }
        }
    } finally { withContext(NonCancellable + Dispatchers.IO) {
        if (descriptor >= 0) close(descriptor)
        temporary?.let { name -> memScoped { val current = alloc<stat>();
            if (lstat(name, current.ptr) == 0 && current.st_dev.toULong() == device && unixInode(current.ptr.reinterpret()) == inode) unlink(name)
        } }
    } }
}
