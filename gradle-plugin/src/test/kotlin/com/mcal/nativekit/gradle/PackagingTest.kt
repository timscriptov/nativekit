package com.mcal.nativekit.gradle

import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.*

class PackagingTest {
    @Test fun captureRuntimePackagesItsDriverAndSeparateNotices() {
        val project = ProjectBuilder.builder().build()
        val file = File(project.projectDir, "capture.zip")
        val task = project.tasks.create("captureRuntime", PrepareAndroidRuntime::class.java)
        task.archive.set(file); task.abi.set("x86_64"); task.component.set("capture")
        task.directory.set(File(project.projectDir, "capture"))
        task.sha256.set(archive(file, mapOf("lib/libnativekit_capture.so" to byteArrayOf(3, 4),
            "licenses/jpeg/LICENSE" to "MIT".encodeToByteArray(), "runtime.properties" to "capture.abi=1".encodeToByteArray())))
        task.unpack()
        val output = task.directory.get().asFile
        assertContentEquals(byteArrayOf(3, 4), File(output, "jni/x86_64/libnativekit_capture.so").readBytes())
        assertEquals("MIT", File(output, "assets/licenses/nativekit/x86_64/capture/licenses/jpeg/LICENSE").readText())
        assertTrue(File(output, "assets/licenses/nativekit/x86_64/capture/runtime.properties").isFile)
        task.component.set("../capture")
        assertFailsWith<IllegalArgumentException> { task.unpack() }
    }
    @Test fun captureAccessDeclarationsAreExplicitAndDoNotMakeHardwareMandatory() {
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.create("captureLauncher", GenerateAndroidLauncher::class.java)
        task.directory.set(File(project.projectDir, "launcher"))
        task.applicationFactory.set("example.DemoApplication"); task.label.set("Capture")
        task.generate()
        val manifest = File(task.directory.get().asFile, "AndroidManifest.xml")
        val initialXml = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest)
        val initialPermissions = initialXml.getElementsByTagName("uses-permission")
        assertEquals(1, initialPermissions.length)
        assertEquals("android.permission.INTERNET", initialPermissions.item(0).attributes.getNamedItem("android:name").nodeValue)
        task.camera.set(true); task.microphone.set(true); task.generate()
        val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest)
        val permissions = xml.getElementsByTagName("uses-permission")
        assertEquals(setOf("android.permission.INTERNET", "android.permission.CAMERA", "android.permission.RECORD_AUDIO"),
            (0 until permissions.length).map { permissions.item(it).attributes.getNamedItem("android:name").nodeValue }.toSet())
        val features = xml.getElementsByTagName("uses-feature")
        assertTrue((0 until features.length).all { features.item(it).attributes.getNamedItem("android:required").nodeValue == "false" })
        task.notifications.set(true); task.generate()
        val notificationsXml = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest)
        val notificationPermissions = notificationsXml.getElementsByTagName("uses-permission")
        assertEquals(1, (0 until notificationPermissions.length).count {
            notificationPermissions.item(it).attributes.getNamedItem("android:name").nodeValue == "android.permission.POST_NOTIFICATIONS"
        })
        task.notifications.set(false); task.generate()
        assertFalse("POST_NOTIFICATIONS" in manifest.readText())
        for (name in androidHostSources) assertTrue(File(task.directory.get().asFile,"java/com/mcal/nativekit/launcher/$name.java").isFile)
        val secureHost = File(task.directory.get().asFile, "java/com/mcal/storage/NativeKitSecrets.java")
        assertTrue(secureHost.isFile)
        assertTrue("getApplicationContext()" in secureHost.readText())
        assertTrue("-keep class com.mcal.storage.NativeKitSecrets" in File(task.directory.get().asFile, "nativekit-android.pro").readText())
        assertTrue(File(task.directory.get().asFile, "java/com/mcal/nativekit/webview/NativeKitWebView.java").isFile)
    }
    @Test fun launcherEscapesLabelsAndRequiresAClassNameRatherThanInjectedCode() {
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.create("launcher", GenerateAndroidLauncher::class.java)
        task.directory.set(File(project.projectDir, "launcher"))
        task.applicationFactory.set("example.DemoApplication")
        task.applicationId.set("example.photos")
        task.label.set("My & your <app> \"test\"")
        task.generate()
        val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(task.directory.get().asFile, "AndroidManifest.xml"))
        assertEquals("My & your <app> \"test\"", xml.getElementsByTagName("application").item(0).attributes.getNamedItem("android:label").nodeValue)
        assertEquals("true", xml.getElementsByTagName("application").item(0).attributes.getNamedItem("android:hasCode").nodeValue)
        assertEquals("com.mcal.nativekit.launcher.NativeKitActivity", xml.getElementsByTagName("activity").item(0).attributes.getNamedItem("android:name").nodeValue)
        for (name in listOf("NativeKitActivity", "NativeKitEditSession")) {
            assertTrue(File(task.directory.get().asFile, "java/com/mcal/nativekit/launcher/$name.java").isFile)
        }
        assertTrue("-keep class com.mcal.nativekit.launcher.NativeKitActivity" in
            File(task.directory.get().asFile, "nativekit-android.pro").readText())
        val source = File(task.directory.get().asFile, "kotlin/NativeKitAndroidEntry.kt").readText()
        assertTrue("example.DemoApplication()" in source)
        assertTrue("ApplicationIdentity(\"example.photos\", \"public\")" in source)
        assertFalse("AndroidSecretStorage.initialize" in source)
        task.applicationFactory.set("example.DemoApplication(); error(\"injected\")")
        assertFailsWith<IllegalArgumentException> { task.generate() }
    }
    private fun archive(file: File, files: Map<String, ByteArray>): String {
        ZipOutputStream(file.outputStream()).use { zip -> files.forEach { (name, bytes) ->
            zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry()
        } }
        return MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
    }
    @Test fun invalidChecksumsPreservePreviouslyVerifiedFiles() {
        val project = ProjectBuilder.builder().build()
        val file = File(project.projectDir, "runtime.zip")
        archive(file, mapOf("lib/libnativekit_runtime.so" to byteArrayOf(1, 2)))
        val task = project.tasks.create("runtime", PrepareAndroidRuntime::class.java)
        val output = File(project.projectDir, "output").apply { mkdirs() }
        val original = File(output, "keep.txt").apply { writeText("previous") }
        task.archive.set(file); task.abi.set("arm64-v8a"); task.directory.set(output); task.sha256.set("0".repeat(64))
        assertFailsWith<IllegalStateException> { task.unpack() }
        assertEquals("previous", original.readText())
    }
    @Test fun verifiedRuntimeIncludesLicensesAndRejectsTraversal() {
        val project = ProjectBuilder.builder().build()
        val file = File(project.projectDir, "runtime.zip")
        val runtime = syntheticAndroidElf()
        val files = mapOf("lib/libnativekit_runtime.so" to runtime,
            "licenses/component/LICENSE" to "MIT".encodeToByteArray(), "include/private.h" to byteArrayOf(9))
        val task = project.tasks.create("runtime", PrepareAndroidRuntime::class.java)
        task.archive.set(file); task.abi.set("arm64-v8a")
        task.directory.set(File(project.projectDir, "output")); task.sha256.set(archive(file, files))
        task.unpack()
        assertContentEquals(runtime, File(task.directory.get().asFile, "jni/arm64-v8a/libnativekit_runtime.so").readBytes())
        assertEquals(setOf("libc.so"), androidElfDependencies(File(task.directory.get().asFile, "jni/arm64-v8a/libnativekit_runtime.so")))
        assertFalse(File(task.directory.get().asFile, "jni/arm64-v8a/libc++_shared.so").exists())
        assertEquals("MIT", File(task.directory.get().asFile, "assets/licenses/nativekit/arm64-v8a/licenses/component/LICENSE").readText())
        assertFalse(File(task.directory.get().asFile, "include").exists())
        task.sha256.set(archive(file, files + ("licenses/../../../../../../../../outside.txt" to byteArrayOf(8))))
        assertFailsWith<IllegalStateException> { task.unpack() }
        assertFalse(File(project.projectDir, "outside.txt").exists())
    }
}
