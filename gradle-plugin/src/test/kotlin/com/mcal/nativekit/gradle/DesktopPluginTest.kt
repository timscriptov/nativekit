package com.mcal.nativekit.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class DesktopPluginTest {
    @Test fun launcherUsesCommonApplicationWithoutApplyingAndroidPlugin() {
        val root = Files.createTempDirectory("nativekit-desktop-plugin-").toFile()
        try {
            File(root, "settings.gradle.kts").writeText("pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }; rootProject.name = \"nativekit-desktop-test\"")
            File(root, "build.gradle.kts").writeText("""
                plugins { id("com.mcal.nativekit.desktop") }
                nativekit { applicationFactory.set("example.Demo"); label.set("Desktop demo") }
                check(!plugins.hasPlugin("com.android.application"))
                check(kotlin.targets.names.containsAll(listOf("linuxX64", "linuxArm64")))
            """.trimIndent())
            val result = GradleRunner.create().withProjectDir(root).withPluginClasspath()
                .withEnvironment(System.getenv().toMutableMap().apply { remove("ANDROID_HOME"); remove("ANDROID_SDK_ROOT") })
                .withArguments("generateNativeKitDesktopLauncher", "--max-workers=1", "--stacktrace",
                    "--gradle-user-home", System.getProperty("gradle.user.home", "${System.getProperty("user.home")}/.gradle"),
                    "-Dorg.gradle.jvmargs=-Xmx1g -XX:ActiveProcessorCount=1").build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":generateNativeKitDesktopLauncher")?.outcome)
            assertTrue(File(root, "build/generated/nativekit/desktop-launcher/NativeKitDesktopEntry.kt").isFile)
            assertFalse(File(root, "src/linuxX64Main").exists()); assertFalse(File(root, "src/linuxArm64Main").exists())
        } finally { root.deleteRecursively() }
    }
}
