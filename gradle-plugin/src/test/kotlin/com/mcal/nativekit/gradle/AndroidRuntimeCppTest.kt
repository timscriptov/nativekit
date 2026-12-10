package com.mcal.nativekit.gradle

import groovy.json.JsonOutput
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class AndroidRuntimeCppTest {
    private fun hash(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
    private fun elf(cpp:Boolean, machine:Int=183):ByteArray {
        val bytes=ByteArray(512);val b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        bytes[0]=127;bytes[1]=69;bytes[2]=76;bytes[3]=70;bytes[4]=2;bytes[5]=1
        b.putShort(16,3);b.putShort(18,machine.toShort());b.putLong(32,64);b.putShort(54,56);b.putShort(56,2)
        b.putInt(64,1);b.putLong(64+32,512);b.putLong(64+48,16384)
        b.putInt(120,2);b.putLong(120+8,200);b.putLong(120+16,200);b.putLong(120+32,64)
        b.putLong(200,5);b.putLong(208,300);b.putLong(216,10);b.putLong(224,64)
        b.putLong(232,1);b.putLong(240,1)
        val name=(if(cpp)"libc++_shared.so" else "libc.so").toByteArray();name.copyInto(bytes,301)
        return bytes
    }
    private fun archive(file:File,cpp:Boolean,machine:Int=183):File {
        val lib=elf(cpp,machine);val cxx=elf(false,machine);val notice="NDK notice".toByteArray()
        val files=linkedMapOf("lib/libnativekit_runtime.so" to lib)
        if(cpp) {
            files["lib/libc++_shared.so"]=cxx;files["licenses/NDK-NOTICE.txt"]=notice
            files["licenses/build.json"]=JsonOutput.toJson(mapOf("target" to "androidNativeArm64","ndkVersion" to "Pkg.Revision = 28.2\n")).toByteArray()
            files["licenses/validation.json"]=JsonOutput.toJson(mapOf("dependencies" to listOf("libc++_shared.so"))).toByteArray()
            files["licenses/package.json"]=JsonOutput.toJson(mapOf("files" to mapOf("lib/libc++_shared.so" to hash(cxx),"licenses/NDK-NOTICE.txt" to hash(notice)))).toByteArray()
        }
        ZipOutputStream(file.outputStream()).use { zip -> files.forEach { (name,data) -> zip.putNextEntry(ZipEntry(name));zip.write(data);zip.closeEntry() } }
        return file
    }
    @Test fun rootOnlyAndSharedWebViewStageOneCppAndClearStaleOutput() {
        val project=ProjectBuilder.builder().build();val file=archive(File(project.projectDir,"root.zip"),true)
        val task=project.tasks.create("rootCpp",PrepareAndroidRuntime::class.java)
        task.archive.set(file);task.sha256.set(hash(file.readBytes()));task.abi.set("arm64-v8a");task.directory.set(File(project.projectDir,"root-out"))
        task.unpack();val out=task.directory.get().asFile
        val cpp=File(out,"jni/arm64-v8a/libc++_shared.so");assertTrue(cpp.isFile)
        task.webViewRequested.set(true);task.unpack();assertFalse(cpp.exists())
        val candidate=File(out,"cpp/arm64-v8a");assertTrue(File(candidate,"libc++_shared.so").isFile)
        archive(file,false);task.sha256.set(hash(file.readBytes()));task.unpack()
        assertFalse(candidate.exists());assertFalse(cpp.exists())
        assertEquals(setOf("libc.so"),androidElfDependencies(File(out,"jni/arm64-v8a/libnativekit_runtime.so")))
    }
    @Test fun mismatchedCppRevisionNoticeAndAbiAreRejected() {
        val project=ProjectBuilder.builder().build();val dir=project.projectDir
        val root=File(dir,"root.so").apply{writeBytes(elf(false))};val helper=File(dir,"helper.so").apply{writeBytes(root.readBytes())}
        val notice=File(dir,"notice").apply{writeText("notice")};val other=File(dir,"other").apply{writeText("notice")}
        requireMatchingAndroidCpp(root,notice,"28.2",helper,other,"28.2")
        assertFailsWith<IllegalStateException>{requireMatchingAndroidCpp(root,notice,"28.2",helper,other,"27")}
        other.writeText("different");assertFailsWith<IllegalStateException>{requireMatchingAndroidCpp(root,notice,"28.2",helper,other,"28.2")}
        other.writeText("notice");helper.appendText("changed");assertFailsWith<IllegalStateException>{requireMatchingAndroidCpp(root,notice,"28.2",helper,other,"28.2")}
        checkWebViewBinary(root,"aarch64",false,true)
        assertFailsWith<IllegalStateException>{checkWebViewBinary(root,"x86_64",false,true)}
        val file=archive(File(dir,"wrong.zip"),true,62);val task=project.tasks.create("wrongAbi",PrepareAndroidRuntime::class.java)
        task.archive.set(file);task.sha256.set(hash(file.readBytes()));task.abi.set("arm64-v8a");task.directory.set(File(dir,"wrong-out"))
        assertFailsWith<IllegalStateException>{task.unpack()}
    }
}
