@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
package com.mcal.capture.apple

import com.mcal.capture.CaptureFailure
import kotlinx.cinterop.*
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSUUID
import platform.posix.*
import kotlin.test.*

private fun create(path:String,text:String) {
    val file=open(path,O_WRONLY or O_CREAT or O_EXCL,0x180)
    check(file>=0)
    try{val bytes=text.encodeToByteArray();bytes.usePinned{check(write(file,it.addressOf(0),bytes.size.toULong())==bytes.size.toLong())}}
    finally{close(file)}
}
private fun contents(path:String):String {
    val file=open(path,O_RDONLY);check(file>=0)
    return try{val bytes=ByteArray(128);val count=bytes.usePinned{read(file,it.addressOf(0),bytes.size.toULong())};check(count>=0);bytes.copyOf(count.toInt()).decodeToString()}
    finally{close(file)}
}
class AppleCaptureOutputTest {
    private fun path()=NSTemporaryDirectory()+"nativekit-capture-"+NSUUID().UUIDString+".mp4"
    @Test fun publicationNeverOverwritesAnExistingDestination() {
        val final=path();create(final,"original")
        val output=AppleCaptureOutput(final,"mp4")
        try{create(output.writerPath,"recording");output.writerStarted();assertFailsWith<CaptureFailure>{output.publish()}}
        finally{output.close()}
        assertEquals("original",contents(final));unlink(final)
    }
    @Test fun cancelledPartialIsRemovedButAReplacedTemporaryFileIsPreserved() {
        val final=path();val output=AppleCaptureOutput(final,"mp4");val temporary=output.writerPath
        create(temporary,"partial");output.writerStarted();output.close()
        assertEquals(-1,access(temporary,F_OK));assertEquals(-1,access(final,F_OK))
        val replaced=AppleCaptureOutput(final,"mp4");val replacement=replaced.writerPath
        create(replacement,"partial");replaced.writerStarted();unlink(replacement);create(replacement,"foreign")
        replaced.close();assertEquals("foreign",contents(replacement));assertEquals(-1,access(final,F_OK))
        unlink(replacement);rmdir(replacement.substringBeforeLast('/'))
    }
    @Test fun validPublicationSurvivesJoinedCleanupAndKeepsTheExactBytes() {
        val final=path();val output=AppleCaptureOutput(final,"mp4")
        create(output.writerPath,"complete media");output.writerStarted();output.publish();output.close()
        assertEquals("complete media",contents(final));assertEquals(-1,access(output.writerPath,F_OK));unlink(final)
    }
}
