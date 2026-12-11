package com.mcal.nativekit.gradle

import groovy.json.JsonOutput
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.security.MessageDigest
import java.util.zip.*
import kotlin.test.*

class DesktopPackagingTest {
    private fun archive(file: File, files: Map<String, String>): File {
        ZipOutputStream(file.outputStream()).use { zip -> files.forEach { (name, value) ->
            zip.putNextEntry(ZipEntry(name)); zip.write(value.encodeToByteArray()); zip.closeEntry()
        } }; return file
    }
    private fun hash(file: File) = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
    @Test fun launcherEscapesKotlinAndRejectsUnsupportedBackends() {
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.create("launcher", GenerateDesktopLauncher::class.java)
        task.directory.set(File(project.projectDir, "launcher")); task.applicationFactory.set("example.Demo")
        task.label.set("Demo \"test\" ${'$'}value\n"); task.width.set(480); task.height.set(360)
        task.backend.set("Auto"); task.software.set(false); task.generate()
        val source = File(task.directory.get().asFile, "NativeKitDesktopEntry.kt").readText()
        assertTrue("NativeKitLinux.run(example.Demo()" in source)
        assertTrue("ApplicationIdentity(\"com.example.nativekit\", \"public\")" in source)
        assertTrue("\\\"test\\\" \\${'$'}value\\u000a" in source)
        task.backend.set("WebGPU"); assertFailsWith<IllegalArgumentException> { task.generate() }
        task.backend.set("Auto"); task.applicationFactory.set("example.Demo(); bad()")
        assertFailsWith<IllegalArgumentException> { task.generate() }
    }
    @Test fun linuxWebViewDefaultsNeedGtkAndExplicitSdlIsRejected() {
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.create("gtkLauncher", GenerateDesktopLauncher::class.java)
        task.directory.set(File(project.projectDir, "gtk-launcher")); task.applicationFactory.set("example.Demo")
        task.label.set("Demo"); task.width.set(640); task.height.set(480); task.backend.set("Auto"); task.software.set(false)
        task.webView.set(true); task.linuxHost.set("sdl")
        assertFailsWith<IllegalArgumentException> { task.generate() }
        task.linuxHost.set("gtk"); task.generate()
        assertTrue("LinuxHostBackend.GTK" in File(task.directory.get().asFile, "NativeKitDesktopEntry.kt").readText())
    }
    @Test fun resourcesValidatePinsPreserveOutputOnFailureAndKeepNotices() {
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.create("resources", PrepareDesktopResources::class.java)
        val runtime = archive(File(project.projectDir, "runtime.zip"), mapOf("lib/libnativekit_runtime.so" to "runtime", "licenses/test.txt" to "MIT"))
        val fontNames = listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf")
        val fonts = archive(File(project.projectDir, "fonts.jar"), fontNames.associate { "fonts/$it" to "font" })
        val output = File(project.projectDir, "output")
        task.runtime.set(runtime); task.sha256.set(hash(runtime)); task.fonts.set(fonts); task.directory.set(output)
        task.unpack(); assertEquals("MIT", File(output, "resources/licenses/nativekit/licenses/test.txt").readText())
        val previous = File(output, "keep.txt").apply { writeText("previous") }
        task.sha256.set("0".repeat(64)); assertFailsWith<IllegalStateException> { task.unpack() }
        assertEquals("previous", previous.readText()); task.sha256.set(hash(runtime))
        archive(fonts, mapOf("../outside.txt" to "invalid")); assertFailsWith<IllegalStateException> { task.unpack() }
        assertEquals("previous", previous.readText()); assertFalse(File(project.projectDir, "outside.txt").exists())
        archive(fonts, mapOf("fonts/Inter.ttf" to "incomplete")); assertFailsWith<IllegalStateException> { task.unpack() }
        assertEquals("previous", previous.readText())
    }
    @Test fun windowsLauncherUsesTheSameCommonFactoryAndNativeBackend() {
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.create("windowsLauncher", GenerateDesktopLauncher::class.java)
        task.directory.set(File(project.projectDir, "launcher")); task.applicationFactory.set("example.Demo")
        task.label.set("Окно \"demo\""); task.width.set(640); task.height.set(480)
        task.host.set("windows"); task.backend.set("DirectX12"); task.software.set(false); task.generate()
        val source = File(task.directory.get().asFile, "NativeKitDesktopEntry.kt").readText()
        assertTrue("NativeKitWindows.run(example.Demo()" in source)
        assertTrue("WindowsWindowOptions(" in source); assertTrue("WgpuBackend.DirectX12" in source)
        assertFalse("NativeKitLinux" in source)
        task.host.set("linux"); assertFailsWith<IllegalArgumentException> { task.generate() }
    }

    @Test fun macLauncherAndBundleResourcesUseSdkHostsAndValidatedArchives() {
        val project = ProjectBuilder.builder().build()
        val launcher = project.tasks.create("macLauncher", GenerateDesktopLauncher::class.java)
        launcher.directory.set(File(project.projectDir, "launcher")); launcher.applicationFactory.set("example.Demo")
        launcher.label.set("Mac & demo"); launcher.width.set(640); launcher.height.set(480)
        launcher.host.set("macos"); launcher.backend.set("Metal"); launcher.software.set(false); launcher.generate()
        assertTrue("NativeKitMacOS.run(example.Demo()" in File(launcher.directory.get().asFile, "NativeKitDesktopEntry.kt").readText())
        launcher.applicationFactory.set("example.class"); assertFailsWith<IllegalArgumentException> { launcher.generate() }
        val task = project.tasks.create("macResources", PrepareDesktopResources::class.java)
        val runtime = archive(File(project.projectDir, "mac-runtime.zip"), mapOf("lib/libnativekit_runtime.dylib" to "engine"))
        val fonts = archive(File(project.projectDir, "mac-fonts.jar"), listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf").associate { "fonts/$it" to "font" })
        val sdl = archive(File(project.projectDir, "mac-sdl.zip"), mapOf("lib/libSDL2.dylib" to "sdl", "licenses/SDL2.txt" to "notice"))
        task.host.set("macos"); task.runtime.set(runtime); task.sha256.set(hash(runtime)); task.fonts.set(fonts)
        task.sdl.set(sdl); task.sdlSha256.set(hash(sdl)); task.directory.set(File(project.projectDir, "mac-output"))
        task.unpack()
        assertEquals("engine", File(task.directory.get().asFile, "Frameworks/libnativekit_runtime.dylib").readText())
        assertEquals("sdl", File(task.directory.get().asFile, "Frameworks/libSDL2.dylib").readText())
        assertEquals("notice", File(task.directory.get().asFile, "Resources/licenses/SDL2/licenses/SDL2.txt").readText())
        assertTrue(File(task.directory.get().asFile, "Resources/fonts/Inter.ttf").isFile)
    }

    @Test fun windowsPackagesBothDllsAndNoticesBeforeReplacingPreviousOutput() {
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.create("windowsResources", PrepareDesktopResources::class.java)
        val runtime = archive(File(project.projectDir, "runtime.zip"), mapOf("lib/nativekit_runtime.dll" to "engine", "licenses/engine.txt" to "MIT"))
        val fontNames = listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf")
        val fonts = archive(File(project.projectDir, "fonts.jar"), fontNames.associate { "fonts/$it" to "font" } + ("fonts/OFL.txt" to "OFL"))
        val sdl = archive(File(project.projectDir, "sdl.zip"), mapOf("SDL2.dll" to "sdl", "README-SDL.txt" to "distribute this notice", ".git-hash" to "upstream"))
        val output = File(project.projectDir, "output")
        task.host.set("windows"); task.runtime.set(runtime); task.sha256.set(hash(runtime))
        task.sdl.set(sdl); task.sdlSha256.set(hash(sdl)); task.fonts.set(fonts); task.directory.set(output)
        task.unpack()
        assertEquals("engine", File(output, "nativekit_runtime.dll").readText())
        assertEquals("sdl", File(output, "SDL2.dll").readText())
        assertEquals("distribute this notice", File(output, "resources/licenses/SDL2/README-SDL.txt").readText())
        assertEquals("MIT", File(output, "resources/licenses/nativekit/licenses/engine.txt").readText())
        assertEquals("OFL", File(output, "resources/fonts/OFL.txt").readText())
        val previous = File(output, "keep.txt").apply { writeText("previous") }
        task.sdlSha256.set("0".repeat(64)); assertFailsWith<IllegalStateException> { task.unpack() }
        assertEquals("previous", previous.readText())
        archive(sdl, mapOf("SDL2.dll" to "sdl")); task.sdlSha256.set(hash(sdl))
        assertFailsWith<IllegalStateException> { task.unpack() }; assertEquals("previous", previous.readText())
        archive(sdl, mapOf("SDL2.dll" to "sdl", "README-SDL.txt" to "notice")); task.sdlSha256.set(hash(sdl))
        archive(fonts, fontNames.associate { "fonts/$it" to "font" } + ("fonts/inter.ttf" to "collision"))
        assertFailsWith<IllegalStateException> { task.unpack() }; assertEquals("previous", previous.readText())
    }

    @Test fun windowsRuntimeClosureRequiresCompleteMatchingEvidenceBeforeAtomicReplacement() {
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.create("windowsClosure", PrepareDesktopResources::class.java)
        fun textHash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).joinToString("") { "%02x".format(it) }
        val dll = "runtime-libgcc"
        fun runtimeFiles(): MutableMap<String, String> {
            val validation = JsonOutput.toJson(mapOf("windowsDependencyClosure" to listOf(mapOf(
                "name" to "libgcc_s_seh-1.dll", "path" to "/private/toolchain/libgcc_s_seh-1.dll",
                "sha256" to textHash(dll), "imports" to listOf("kernel32.dll")))))
            val proof = JsonOutput.toJson(mapOf("dlls" to mapOf("libgcc_s_seh-1.dll" to textHash(dll)),
                "files" to mapOf("LICENSE.txt" to textHash("license")), "licenseFiles" to listOf("LICENSE.txt"),
                "runtimeExceptionFiles" to listOf("LICENSE.txt"), "attributionFiles" to listOf("LICENSE.txt")))
            val files = linkedMapOf("lib/nativekit_runtime.dll" to "engine", "lib/libgcc_s_seh-1.dll" to dll,
                "licenses/validation.json" to validation, "licenses/mingw/LICENSE.txt" to "license", "licenses/mingw/provenance.json" to proof)
            val hashes = files.mapValues { textHash(it.value) }
            files["licenses/package.json"] = JsonOutput.toJson(mapOf("target" to "mingwX64", "files" to hashes))
            return files
        }
        val runtime = File(project.projectDir, "closure-runtime.zip")
        val fonts = archive(File(project.projectDir, "closure-fonts.jar"),
            listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf").associate { "fonts/$it" to "font" })
        val sdl = archive(File(project.projectDir, "closure-sdl.zip"), mapOf("SDL2.dll" to "sdl", "README-SDL.txt" to "notice"))
        val output = File(project.projectDir, "closure-output")
        task.host.set("windows"); task.runtime.set(runtime); task.fonts.set(fonts); task.sdl.set(sdl)
        task.sdlSha256.set(hash(sdl)); task.directory.set(output)
        fun apply(files: Map<String, String>) { archive(runtime, files); task.sha256.set(hash(runtime)); task.unpack() }
        apply(runtimeFiles())
        assertEquals(dll, File(output, "libgcc_s_seh-1.dll").readText())
        assertEquals("license", File(output, "resources/licenses/nativekit/licenses/mingw/LICENSE.txt").readText())
        val previous = File(output, "keep.txt").apply { writeText("previous") }
        val badCases = listOf(
            runtimeFiles().apply { put("lib/extra.dll", "unauthorised") },
            runtimeFiles().apply { remove("lib/libgcc_s_seh-1.dll") },
            runtimeFiles().apply { put("lib/libgcc_s_seh-1.dll", "tampered") },
            runtimeFiles().apply { put("lib/LIBGCC_S_SEH-1.DLL", dll) },
            runtimeFiles().apply { put("../escape.dll", "escape") },
            runtimeFiles().apply { remove("licenses/package.json") },
            runtimeFiles().apply { remove("licenses/validation.json") },
            runtimeFiles().apply { put("licenses/mingw/provenance.json", "{}") },
            runtimeFiles().apply { put("licenses/package.json", JsonOutput.toJson(mapOf("target" to "linuxX64", "files" to emptyMap<String, String>()))) },
        )
        for (invalid in badCases) {
            assertFailsWith<IllegalStateException> { apply(invalid) }
            assertEquals("previous", previous.readText())
            assertEquals(dll, File(output, "libgcc_s_seh-1.dll").readText())
        }
        // A successful legacy update removes an old closure without retaining stale DLLs.
        apply(mapOf("lib/nativekit_runtime.dll" to "legacy"))
        assertFalse(File(output, "libgcc_s_seh-1.dll").exists())
        assertFalse(previous.exists())
        assertEquals("legacy", File(output, "nativekit_runtime.dll").readText())
    }

    @Test fun windowsRootUsesLargerBoundWithoutBufferingOrReplacingOnFailure() {
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.create("windowsLargeRoot", PrepareDesktopResources::class.java)
        val runtime = File(project.projectDir, "large-runtime.zip")
        val names = listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf")
        val fonts = archive(File(project.projectDir, "large-fonts.jar"), names.associate { "fonts/$it" to "font" })
        val sdl = archive(File(project.projectDir, "large-sdl.zip"), mapOf("SDL2.dll" to "sdl", "README-SDL.txt" to "notice"))
        val output = File(project.projectDir, "large-output")
        task.host.set("windows"); task.runtime.set(runtime); task.fonts.set(fonts); task.sdl.set(sdl)
        task.sdlSha256.set(hash(sdl)); task.directory.set(output)
        fun encodeHash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        fun largeArchive(size: Long, withEvidence: Boolean): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val block = ByteArray(64 * 1024) { (it % 251).toByte() }
            ZipOutputStream(runtime.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("lib/nativekit_runtime.dll"))
                var remaining = size
                while (remaining > 0) {
                    val count = minOf(remaining, block.size.toLong()).toInt()
                    zip.write(block, 0, count); digest.update(block, 0, count); remaining -= count
                }
                zip.closeEntry()
                val rootHash = digest.digest().joinToString("") { "%02x".format(it) }
                if (withEvidence) {
                    val validation = JsonOutput.toJson(mapOf("windowsDependencyClosure" to emptyList<Any>()))
                    val validationBytes = validation.encodeToByteArray()
                    val inventory = JsonOutput.toJson(mapOf("target" to "mingwX64", "files" to mapOf(
                        "lib/nativekit_runtime.dll" to rootHash, "licenses/validation.json" to encodeHash(validationBytes))))
                    for ((name, value) in listOf("licenses/validation.json" to validation, "licenses/package.json" to inventory)) {
                        zip.putNextEntry(ZipEntry(name)); zip.write(value.encodeToByteArray()); zip.closeEntry()
                    }
                }
                return rootHash
            }
        }
        fun stagedHash(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input ->
                val block = ByteArray(64 * 1024)
                while (true) { val count = input.read(block); if (count < 0) break; digest.update(block, 0, count) }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        val expected = largeArchive(32L * 1024 * 1024 + 50_479, withEvidence = true)
        task.sha256.set(hash(runtime)); task.unpack()
        assertEquals(expected, stagedHash(File(output, "nativekit_runtime.dll")))
        val previous = File(output, "keep.txt").apply { writeText("previous") }
        for (evidence in listOf(true, false)) {
            largeArchive(64L * 1024 * 1024 + 1, withEvidence = evidence)
            task.sha256.set(hash(runtime)); assertFailsWith<IllegalStateException> { task.unpack() }
            assertEquals("previous", previous.readText())
            assertEquals(expected, stagedHash(File(output, "nativekit_runtime.dll")))
        }
        largeArchive(32L * 1024 * 1024 + 50_479, withEvidence = true)
        task.sha256.set(hash(runtime))
        ZipOutputStream(fonts.outputStream()).use { zip ->
            for (name in names) { zip.putNextEntry(ZipEntry("fonts/$name")); zip.write("font".encodeToByteArray()); zip.closeEntry() }
            zip.putNextEntry(ZipEntry("fonts/OFL.txt"))
            val block = ByteArray(64 * 1024)
            repeat(512) { zip.write(block) }
            zip.write(0); zip.closeEntry()
        }
        assertFailsWith<IllegalStateException> { task.unpack() }
        assertEquals("previous", previous.readText())
    }

}
