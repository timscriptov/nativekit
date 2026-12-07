package com.mcal.nativekit.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class BrowserPluginTest {
    @Test fun browserGeneratesLauncherWithoutAndroidSdkOrApplicationPlatformSources() {
        val root = Files.createTempDirectory("nativekit-browser-plugin-").toFile()
        try {
            File(root, "settings.gradle.kts").writeText("""
                pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
                rootProject.name = "nativekit-browser-test"
            """.trimIndent())
            File(root, "build.gradle.kts").writeText("""
                plugins { id("com.mcal.nativekit.browser") }
                nativekit { applicationFactory.set("example.DemoApplication"); label.set("Browser demo") }
                check(!plugins.hasPlugin("com.android.application"))
                check(kotlin.targets.names.contains("wasmJs"))
            """.trimIndent())
            val environment = System.getenv().toMutableMap().apply {
                remove("ANDROID_HOME"); remove("ANDROID_SDK_ROOT")
            }
            val result = GradleRunner.create().withProjectDir(root).withPluginClasspath()
                .withEnvironment(environment)
                .withArguments("generateNativeKitBrowserLauncher", "--max-workers=1", "--stacktrace",
                    "--gradle-user-home", System.getProperty("gradle.user.home", "${System.getProperty("user.home")}/.gradle"),
                    "-Dorg.gradle.jvmargs=-Xmx1g -XX:ActiveProcessorCount=1")
                .build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":generateNativeKitBrowserLauncher")?.outcome)
            assertTrue(File(root, "build/generated/nativekit/browser-launcher/resources/index.html").isFile)
            assertTrue(File(root, "build/generated/nativekit/browser-launcher/kotlin/NativeKitBrowserEntry.kt").isFile)
            assertFalse(File(root, "src/wasmJsMain").exists())
            assertFalse(File(root, "local.properties").exists())
        } finally { root.deleteRecursively() }
    }
}
