package com.mcal.nativekit.gradle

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
        assertTrue("\\\"test\\\" \\${'$'}value\\u000a" in source)
        task.backend.set("WebGPU"); assertFailsWith<IllegalArgumentException> { task.generate() }
        task.backend.set("Auto"); task.applicationFactory.set("example.Demo(); bad()")
        assertFailsWith<IllegalArgumentException> { task.generate() }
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
}
