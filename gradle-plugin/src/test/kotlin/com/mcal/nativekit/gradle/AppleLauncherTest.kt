package com.mcal.nativekit.gradle

import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class AppleLauncherTest {
    private fun archive(file: File, entries: Map<String, String>): File {
        ZipOutputStream(file.outputStream()).use { zip -> entries.forEach { (name, value) ->
            zip.putNextEntry(ZipEntry(name)); zip.write(value.toByteArray()); zip.closeEntry()
        } }; return file
    }
    private fun hash(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
    @Test fun generatedIosLauncherAndPlistUseOneCommonFactoryAndEscapeMetadata() {
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.create("iosLauncher", GenerateAppleLauncher::class.java)
        task.applicationFactory.set("example.Demo"); task.applicationId.set("example.demo")
        task.label.set("Demo & <one>"); task.versionName.set("1.2.3"); task.versionCode.set(7)
        task.minimumVersion.set("13.0"); task.camera.set(true); task.microphone.set(true)
        task.cameraUsageDescription.set("Camera & photos"); task.microphoneUsageDescription.set("Record <audio>")
        task.directory.set(File(project.projectDir, "generated-ios")); task.generate()
        val source = File(task.directory.get().asFile, "NativeKitIOSLauncher.kt").readText()
        val plist = File(task.directory.get().asFile, "Info.plist").readText()
        assertTrue("NativeKitIOS.createController(example.Demo().withIdentity(" in source)
        assertTrue("ApplicationIdentity(\"example.demo\", \"public\")" in source)
        assertTrue("applicationDidBecomeActive" in source && "applicationWillResignActive" in source && "controller?.close()" in source)
        assertTrue("Demo &amp; &lt;one&gt;" in plist && "Camera &amp; photos" in plist && "Record &lt;audio&gt;" in plist)
        task.applicationFactory.set("example.Demo(); attack()"); assertFailsWith<IllegalArgumentException> { task.generate() }
        task.applicationFactory.set("example.Demo"); task.cameraUsageDescription.set(" "); assertFailsWith<IllegalArgumentException> { task.generate() }
        task.cameraUsageDescription.set("camera"); task.label.set("bad\u0000name"); assertFailsWith<IllegalStateException> { task.generate() }
    }
    @Test fun unsupportedAppleMinimumAndMalformedIdsFailBeforeWriting() {
        assertFailsWith<IllegalArgumentException> { appleInfoPlist("bad/id", "demo", "1.0", 1, "13.0", false, false, "", "", true) }
        assertFailsWith<IllegalArgumentException> { appleInfoPlist("example.demo", "demo", "1.0", 1, "12.0", false, false, "", "", true) }
        val plist = appleInfoPlist("example.demo", "demo", "1.0", 1, "13.0", false, false, "", "", true)
        assertFalse("NSCameraUsageDescription" in plist); assertFalse("NSMicrophoneUsageDescription" in plist)
    }
    @Test fun iosResourcesCheckPinsAndKeepPreviousOutputOnFailure() {
        val project = ProjectBuilder.builder().build()
        val runtime = archive(File(project.projectDir, "ios-runtime.zip"), mapOf("lib/libnativekit_runtime.a" to "archive", "licenses/notice.txt" to "notice"))
        val fontNames = listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf")
        val fonts = archive(File(project.projectDir, "ios-fonts.zip"), fontNames.associate { "fonts/$it" to "font" })
        val task = project.tasks.create("iosResources", PrepareAppleResources::class.java)
        task.runtime.set(runtime); task.sha256.set(hash(runtime)); task.fonts.set(fonts); task.directory.set(File(project.projectDir, "ios-output"))
        task.unpack()
        assertEquals("archive", File(task.directory.get().asFile, "lib/libnativekit_runtime.a").readText())
        assertTrue(File(task.directory.get().asFile, "fonts/Inter.ttf").isFile)
        val keep = File(task.directory.get().asFile, "keep.txt").apply { writeText("previous") }
        task.sha256.set("0".repeat(64)); assertFailsWith<IllegalStateException> { task.unpack() }; assertEquals("previous", keep.readText())
        task.sha256.set(hash(runtime)); archive(fonts, mapOf("../escape" to "bad"))
        assertFailsWith<IllegalStateException> { task.unpack() }; assertEquals("previous", keep.readText())
    }
}
