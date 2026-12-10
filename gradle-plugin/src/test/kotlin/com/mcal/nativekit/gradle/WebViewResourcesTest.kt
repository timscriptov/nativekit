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

class WebViewResourcesTest {
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun json(value: Any?): ByteArray = JsonOutput.toJson(value).toByteArray()
    private fun fixture(path: File, target: String, wrongMachine: Boolean = false): File {
        val android = target.startsWith("android"); val linux = target.startsWith("linux"); val windows = target == "mingwX64"
        val arm = target.endsWith("Arm64"); val data = ByteArray(if (windows) 128 else 120)
        val elf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        if (windows) {
            data[0] = 77; data[1] = 90; elf.putInt(0x3c, 64); elf.putInt(64, 0x4550)
            elf.putShort(68, 0x8664.toShort()); elf.putShort(86, 0x2000); elf.putShort(88, 0x20b)
        } else {
            data[0] = 127; data[1] = 69; data[2] = 76; data[3] = 70; data[4] = 2; data[5] = 1
            elf.putShort(16, 3); elf.putShort(18, (if (wrongMachine) 3 else if (arm) 183 else 62).toShort())
            elf.putLong(32, 64); elf.putShort(54, 56); elf.putShort(56, 1); elf.putInt(64, 1); elf.putLong(112, if (android) 16384 else 4096)
        }
        val exports = checkNotNull(javaClass.getResourceAsStream("/nativekit/webview/exports.txt")).bufferedReader().useLines {
            lines -> lines.map(String::trim).filter { it.isNotEmpty() && !it.startsWith('#') && (linux || it.startsWith("nk_webview_")) }.sorted().toList()
        }
        val abi = mapOf("webview" to 1, "gtkHost" to if (linux) 1 else null, "pointerBits" to 64, "requiredExports" to exports)
        val binary = mapOf("architecture" to if (arm) "aarch64" else "x86_64", "format" to if (windows) "PE32+" else "ELF64", "exports" to exports,
            "nativeDependencies" to (if (android) listOf("libc++_shared.so") else emptyList<String>()), "loadSegmentAlignments" to listOf(if (android) 16384 else 4096))
        val source = "origin".toByteArray()
        val build = mutableMapOf<String, Any?>("formatVersion" to 1, "target" to target, "librarySha256" to hash(data),
            "binaryInspection" to binary, "sourceSha256" to mapOf("ORIGIN.txt" to hash(source)))
        if (android) { build["androidMinimumApi"] = 26; build["ndkRevision"] = "test" }
        val library = if (windows) "lib/nativekit_webview.dll" else "lib/libnativekit_webview.so"
        val entries = linkedMapOf(library to data, "metadata/abi.json" to json(abi),
            "metadata/build-info.json" to json(build), "metadata/exports.txt" to (exports.joinToString("\n") + "\n").toByteArray(),
            "metadata/source/ORIGIN.txt" to source, "notices/NativeKit-LICENSE.txt" to "license".toByteArray(),
            "notices/NativeKit-ORIGIN.txt" to source, "notices/EXTERNAL-DEPENDENCIES.txt" to "external".toByteArray())
        if (windows) entries["notices/WEBVIEW2-LICENSE.txt"] = "vendor".toByteArray()
        val manifest = mapOf("formatVersion" to 1, "artifactId" to "runtime-webview-${target.lowercase()}", "version" to "test", "target" to target,
            "abi" to abi, "binary" to binary, "bundledNativeFiles" to listOf(library), "externalRequirements" to listOf("system"),
            "entries" to entries.mapValues { mapOf("sha256" to hash(it.value), "size" to it.value.size) })
        entries["metadata/manifest.json"] = json(manifest)
        ZipOutputStream(path.outputStream()).use { zip -> entries.forEach { (name, bytes) -> zip.putNextEntry(ZipEntry(name)); zip.write(bytes); zip.closeEntry() } }
        return path
    }
    @Test fun androidHelperStagesOnlyWhenRequestedAndChecksArchitecture() {
        val project = ProjectBuilder.builder().build()
        val archive = fixture(File(project.projectDir, "android-helper.zip"), "androidNativeArm64")
        val task = project.tasks.create("helper", PrepareWebViewHelper::class.java)
        task.archives.from(archive); task.sha256.set(hash(archive.readBytes())); task.target.set("androidNativeArm64")
        task.sdkVersion.set("test"); task.androidAbi.set("arm64-v8a"); task.directory.set(File(project.projectDir, "helper-output"))
        val ndk = File(project.projectDir, "fake-ndk").apply { mkdirs() }
        val cpp = File(ndk, "libc++_shared.so")
        java.util.zip.ZipFile(archive).use { zip -> cpp.writeBytes(zip.getInputStream(zip.getEntry("lib/libnativekit_webview.so")).readBytes()) }
        val props = File(ndk, "source.properties").apply { writeText("Pkg.Revision = test\n") }
        val notice = File(ndk, "NOTICE").apply { writeText("NDK notice") }
        task.androidRuntimeFiles.from(cpp, props, notice)
        task.unpack()
        val output = task.directory.get().asFile
        assertTrue(File(output, "jni/arm64-v8a/libnativekit_webview.so").isFile)
        assertTrue(File(output, "jni/arm64-v8a/libc++_shared.so").isFile)
        assertTrue(File(output, "assets/licenses/nativekit/arm64-v8a/webview/NDK-NOTICE.txt").isFile)
        assertTrue(File(output, "assets/licenses/nativekit/arm64-v8a/webview/notices/NativeKit-LICENSE.txt").isFile)
        props.writeText("Pkg.Revision = wrong\n")
        assertFailsWith<IllegalStateException> { task.unpack() }
        assertTrue(File(output, "jni/arm64-v8a/libnativekit_webview.so").isFile)
        props.writeText("Pkg.Revision = test\n")
        fixture(archive, "androidNativeArm64", wrongMachine = true); task.sha256.set(hash(archive.readBytes()))
        assertFailsWith<IllegalStateException> { task.unpack() }
        assertTrue(File(output, "jni/arm64-v8a/libnativekit_webview.so").isFile)
        task.requested.set(false); task.archives.setFrom(emptyList<File>()); task.sha256.set(""); task.unpack()
        assertFalse(output.exists())
    }
    @Test fun linuxHelperIsStagedInSdkLibraryDirectory() {
        val project = ProjectBuilder.builder().build()
        val archive = fixture(File(project.projectDir, "linux-helper.zip"), "linuxX64")
        val task = project.tasks.create("helperLinux", PrepareWebViewHelper::class.java)
        task.archives.from(archive); task.sha256.set(hash(archive.readBytes())); task.target.set("linuxX64")
        task.sdkVersion.set("test"); task.directory.set(File(project.projectDir, "helper-output")); task.unpack()
        assertTrue(File(task.directory.get().asFile, "lib/libnativekit_webview.so").isFile)
    }
    @Test fun windowsHelperAndVendorNoticeAreStagedBesideRuntime() {
        val project = ProjectBuilder.builder().build()
        val archive = fixture(File(project.projectDir, "windows-helper.zip"), "mingwX64")
        val task = project.tasks.create("helperWindows", PrepareWebViewHelper::class.java)
        task.archives.from(archive); task.sha256.set(hash(archive.readBytes())); task.target.set("mingwX64")
        task.sdkVersion.set("test"); task.directory.set(File(project.projectDir, "helper-output")); task.unpack()
        assertTrue(File(task.directory.get().asFile, "nativekit_webview.dll").isFile)
        assertTrue(File(task.directory.get().asFile, "resources/licenses/nativekit/webview/notices/WEBVIEW2-LICENSE.txt").isFile)
    }
}
