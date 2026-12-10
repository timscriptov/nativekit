package com.mcal.nativekit.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class ApplePluginTest {
    @Test fun iosGenerationUsesCommonFactoryWithoutAnApplicationAdapter() {
        val root = Files.createTempDirectory("nativekit-apple-plugin-").toFile()
        try {
            File(root, "settings.gradle.kts").writeText("pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }; rootProject.name = \"nativekit-apple-test\"")
            File(root, "build.gradle.kts").writeText("""
                plugins { id("com.mcal.nativekit.apple") }
                nativekit { applicationFactory.set("example.Demo"); camera.set(true) }
                check(kotlin.targets.names.containsAll(listOf("iosArm64", "iosSimulatorArm64")))
            """.trimIndent())
            val result = GradleRunner.create().withProjectDir(root).withPluginClasspath()
                .withArguments("generateNativeKitIOSLauncher", "--max-workers=1", "--stacktrace").build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":generateNativeKitIOSLauncher")?.outcome)
            val source = File(root, "build/generated/nativekit/ios-launcher/NativeKitIOSLauncher.kt").readText()
            assertTrue("NativeKitIOS.createController(example.Demo().withIdentity(" in source)
            assertTrue(File(root, "build/generated/nativekit/ios-launcher/Info.plist").readText().contains("NSCameraUsageDescription"))
            assertFalse(File(root, "src/iosMain").exists())
        } finally { root.deleteRecursively() }
    }
    @Test fun finalAppleTasksRejectNonMacHostsExplicitly() {
        if (System.getProperty("os.name").startsWith("Mac", ignoreCase = true)) return
        val project = ProjectBuilder.builder().build()
        val task = project.tasks.create("checkApple", VerifyAppleToolchain::class.java)
        val error = assertFailsWith<IllegalStateException> { task.verify() }
        assertTrue(error.message.orEmpty().contains("macOS and Xcode"))
    }
}
