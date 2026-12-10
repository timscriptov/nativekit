package com.mcal.nativekit.gradle

import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class BrowserPackagingTest {
    @Test fun launcherUsesCommonApplicationAndEscapesHtml() {
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.create("launcher", GenerateBrowserLauncher::class.java)
        task.directory.set(File(project.projectDir, "launcher"))
        task.applicationFactory.set("example.DemoApplication")
        task.applicationId.set("example.2-demo")
        task.label.set("Demo </title><script>bad()</script> & \"test\"")
        task.generate()
        val root = task.directory.get().asFile
        val html = File(root, "resources/index.html").readText()
        assertTrue("Demo &lt;/title&gt;&lt;script&gt;bad()&lt;/script&gt; &amp; &quot;test&quot;" in html)
        assertFalse("<script>bad()" in html)
        assertTrue("nativekit-loader.js" in html)
        assertTrue("unhandledrejection" in File(root, "resources/nativekit-loader.js").readText())
        assertTrue("NativeKitBrowser.launchPage { example.DemoApplication().withIdentity(" in
            File(root, "kotlin/NativeKitBrowserEntry.kt").readText())
        assertTrue("ApplicationIdentity(\"example.2-demo\", \"public\")" in File(root, "kotlin/NativeKitBrowserEntry.kt").readText())
        task.applicationFactory.set("example.Factory(); bad()")
        assertFailsWith<IllegalArgumentException> { task.generate() }
    }

    private fun archive(file: File, files: Map<String, String>): File {
        ZipOutputStream(file.outputStream()).use { zip -> files.forEach { (name, value) ->
            zip.putNextEntry(ZipEntry(name)); zip.write(value.encodeToByteArray()); zip.closeEntry()
        } }
        return file
    }

    @Test fun resourcesRetainLicensesAcceptIdenticalDuplicatesAndRemoveObsoleteFiles() {
        val project = ProjectBuilder.builder().build()
        val one = archive(File(project.projectDir, "one.jar"), mapOf(
            "nativekit/renderer/1/engine.wasm" to "wasm", "nativekit/renderer/1/LICENSE.txt" to "MIT",
            "fonts/Inter.ttf" to "font", "META-INF/MANIFEST.MF" to "ignored"))
        val two = archive(File(project.projectDir, "two.jar"), mapOf("fonts/Inter.ttf" to "font"))
        val task = project.tasks.create("resources", PrepareBrowserResources::class.java)
        val output = File(project.projectDir, "output")
        task.directory.set(output); task.archives.from(one, two)
        task.unpack()
        assertEquals("MIT", File(output, "nativekit/renderer/1/LICENSE.txt").readText())
        assertEquals("font", File(output, "fonts/Inter.ttf").readText())
        assertFalse(File(output, "META-INF").exists())
        archive(one, mapOf("fonts/Inter.ttf" to "font"))
        task.unpack()
        assertFalse(File(output, "nativekit").exists())
    }

    @Test fun invalidArchivesPreserveOutputAndCannotOverwriteApplicationFiles() {
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.create("resources", PrepareBrowserResources::class.java)
        val output = File(project.projectDir, "output").apply { mkdirs() }
        val previous = File(output, "keep.txt").apply { writeText("previous") }
        task.directory.set(output)
        val jar = File(project.projectDir, "resources.jar")
        task.archives.from(jar)
        for (path in listOf("../outside.txt", "nativekit/../../outside.txt", "nativekit/one\\two", "index.html", "nativekit-app.js")) {
            archive(jar, mapOf(path to "unsafe"))
            assertFailsWith<IllegalStateException>(path) { task.unpack() }
            assertEquals("previous", previous.readText())
        }
        val other = archive(File(project.projectDir, "other.jar"), mapOf("fonts/Inter.ttf" to "different"))
        archive(jar, mapOf("fonts/Inter.ttf" to "original"))
        task.archives.from(other)
        assertFailsWith<IllegalStateException> { task.unpack() }
        assertEquals("previous", previous.readText())
        assertFalse(File(project.projectDir, "outside.txt").exists())
        task.archives.setFrom(jar)
        task.requiredPaths.set(listOf("nativekit/renderer/missing.wasm"))
        assertFailsWith<IllegalStateException> { task.unpack() }
        assertEquals("previous", previous.readText())
    }
}
