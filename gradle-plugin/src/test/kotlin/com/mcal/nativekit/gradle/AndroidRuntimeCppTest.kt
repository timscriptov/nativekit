package com.mcal.nativekit.gradle

import groovy.json.JsonOutput
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class AndroidRuntimeCppTest {
    private fun hash(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){"%02x".format(it)}
    private fun archive(file:File,cpp:Boolean,machine:Int=183):File {
        val lib=syntheticAndroidElf(cpp,machine);val cxx=syntheticAndroidElf(false,machine);val notice="NDK notice".toByteArray()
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
        val root=File(dir,"root.so").apply{writeBytes(syntheticAndroidElf(false))};val helper=File(dir,"helper.so").apply{writeBytes(root.readBytes())}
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
