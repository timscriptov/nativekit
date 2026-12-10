package com.mcal.nativekit.gradle

import groovy.json.JsonOutput
import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.nio.file.Files
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

/** Resolves a real Gradle module graph, including a transitive wasm-js module. */
class BrowserResourceIntegrationTest {
    private val group="com.github.timscriptov.nativekit"
    private val version get()=nativeKitVersion()
    private fun fixture(root: File, complete: Boolean) {
        val repo=File(root,"repo")
        fun module(name: String, dependencies: List<String> = emptyList()) {
            val directory=File(repo,"${group.replace('.','/')}/$name/$version").apply { mkdirs() }
            File(directory,"$name-$version.pom").writeText("""<project><modelVersion>4.0.0</modelVersion><groupId>$group</groupId><artifactId>$name</artifactId><version>$version</version><!-- do_not_remove: published-with-gradle-metadata --></project>""")
            File(directory,"$name-$version.module").writeText(JsonOutput.toJson(mapOf(
                "formatVersion" to "1.1", "component" to mapOf("group" to group,"module" to name,"version" to version),
                "variants" to listOf(mapOf("name" to "wasmJsApiElements", "attributes" to mapOf(
                    "org.gradle.category" to "library","org.gradle.usage" to "kotlin-api",
                    "org.jetbrains.kotlin.platform.type" to "wasm","org.jetbrains.kotlin.wasm.target" to "js"),
                    "dependencies" to dependencies.map { mapOf("group" to group,"module" to it,"version" to mapOf("requires" to version)) })),
            )))
        }
        fun resources(name: String, classifier: String, paths: List<String>) {
            val directory=File(repo,"${group.replace('.','/')}/$name/$version").apply { mkdirs() }
            ZipOutputStream(File(directory,"$name-$version-$classifier.jar").outputStream()).use { zip ->
                for (path in paths) {
                    zip.putNextEntry(ZipEntry(path)); zip.write(path.encodeToByteArray()); zip.closeEntry()
                }
            }
        }
        module("platform",listOf("media-wasm-js", "image-wasm-js")); module("media-wasm-js"); module("media"); module("image-wasm-js"); module("image"); module("rhi"); module("text")
        val renderer=Properties().apply {
            NativeKitBrowserPlugin::class.java.getResourceAsStream("/nativekit-runtime.properties")!!.use(::load)
        }.getProperty("rendererWasm.release").removePrefix("renderer-wasm-")
        resources("rhi","wasm-resources",listOf("nativekit/renderer/$renderer/nativekit-renderer.mjs","nativekit/renderer/$renderer/nativekit-canvas2d.mjs","nativekit/renderer/$renderer/renderer_bg.wasm"))
        resources("text","wasm-resources",listOf("nativekit/text/nativekit-text.wasm","nativekit/text/nativekit-text-engine.mjs"))
        resources("text","resources",listOf("Inter","JetBrainsMono-Regular","NotoSerif","NotoSansArabic","NotoSansHebrew").map { "fonts/$it.ttf" })
        resources("media","resources",listOf("nativekit-media.mjs","nativekit-media-worker.mjs","nativekit-media-engine.mjs","nativekit-video-color.mjs",
            "LICENSE.txt","SOURCE.txt","Cargo.lock","licenses/dependencies.json").map { "nativekit/media/$it" } +
            if (complete) listOf("nativekit/media/nativekit-media.wasm") else emptyList())
        resources("image", "resources", listOf("nativekit/image/nativekit-image.mjs", "nativekit/image/nativekit-image-worker.mjs", "nativekit/image/nativekit-image.wasm"))
        File(root,"settings.gradle").writeText("rootProject.name = 'nativekit-browser-resources-test'\n")
        File(root,"build.gradle").writeText("""
            plugins { id 'com.mcal.nativekit.browser' }
            nativekit { applicationFactory.set('example.Demo'); label.set('Media') }
            repositories {
                maven { url = uri('repo'); metadataSources { gradleMetadata(); mavenPom(); artifact() } }
                mavenCentral()
            }
        """.trimIndent())
    }
    private fun runner(root: File)=GradleRunner.create().withProjectDir(root).withPluginClasspath()
        .withEnvironment(System.getenv().toMutableMap().apply { remove("ANDROID_HOME"); remove("ANDROID_SDK_ROOT") })
        .withArguments("wasmJsProcessResources","--offline","--max-workers=1","--stacktrace",
            "--gradle-user-home",System.getProperty("gradle.user.home","${System.getProperty("user.home")}/.gradle"),
            "-Dorg.gradle.jvmargs=-Xmx1g -XX:ActiveProcessorCount=1")
    @Test fun transitiveMediaPacksItsDriverAndNoticesWithoutApplicationAdapters() {
        val root=Files.createTempDirectory("nativekit-browser-media-").toFile()
        try {
            fixture(root,true); val result=runner(root).build()
            assertEquals(TaskOutcome.SUCCESS,result.task(":prepareNativeKitBrowserResources")?.outcome)
            val resources=File(root,"build/processedResources/wasmJs/main")
            assertTrue(File(resources,"nativekit/media/nativekit-media.wasm").isFile)
            assertTrue(File(resources,"nativekit/media/nativekit-media-worker.mjs").isFile)
            assertTrue(File(resources,"nativekit/image/nativekit-image.wasm").isFile)
            assertTrue(File(resources,"nativekit/media/licenses/dependencies.json").isFile)
            assertTrue(File(resources,"index.html").isFile)
            assertFalse(File(root,"src/wasmJsMain").exists()); assertFalse(File(root,"local.properties").exists())
        } finally { root.deleteRecursively() }
    }
    @Test fun incompleteMediaArtifactFailsBeforeReplacingUsableResources() {
        val root=Files.createTempDirectory("nativekit-browser-media-incomplete-").toFile()
        try {
            fixture(root,true); runner(root).build()
            val previous=File(root,"build/generated/nativekit/browser-resources/nativekit/media/nativekit-media.wasm")
            val bytes=previous.readBytes()
            fixture(root,false)
            val result=runner(root).buildAndFail()
            assertTrue("Missing NativeKit browser resource: nativekit/media/nativekit-media.wasm" in result.output,result.output.takeLast(8000))
            assertContentEquals(bytes,previous.readBytes())
        } finally { root.deleteRecursively() }
    }
}
