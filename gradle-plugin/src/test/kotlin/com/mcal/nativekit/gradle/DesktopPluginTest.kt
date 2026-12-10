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
                check(kotlin.targets.names.containsAll(listOf("linuxX64", "linuxArm64", "mingwX64", "macosArm64", "macosX64")))
                val windows = kotlin.targets.getByName("mingwX64") as org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
                val windowsApps = windows.binaries.filterIsInstance<org.jetbrains.kotlin.gradle.plugin.mpp.Executable>()
                check(windowsApps.size == 2)
                check(windowsApps.all { "-Wl,--subsystem,windows" in it.linkerOpts })
                check(windowsApps.none { app -> app.linkerOpts.any { it.contains("rpath") } })
                check("installNativeKitMingwX64Release" in tasks.names)
                val packagedRuntimePath = "-Wl,-rpath," + '$' + "ORIGIN/lib"
                for (targetName in listOf("linuxX64", "linuxArm64")) {
                    val target = kotlin.targets.getByName(targetName) as org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
                    val executables = target.binaries.filterIsInstance<org.jetbrains.kotlin.gradle.plugin.mpp.Executable>()
                    check(executables.size == 2)
                    check(executables.all { packagedRuntimePath in it.linkerOpts }) {
                        executables.map { it.name + ": " + it.linkerOpts }.joinToString()
                    }
                }
            """.trimIndent())
            val result = GradleRunner.create().withProjectDir(root).withPluginClasspath()
                .withEnvironment(System.getenv().toMutableMap().apply { remove("ANDROID_HOME"); remove("ANDROID_SDK_ROOT") })
                .withArguments("generateNativeKitDesktopLauncher", "generateNativeKitWindowsLauncher", "generateNativeKitMacOSLauncher", "--max-workers=1", "--stacktrace",
                    "--gradle-user-home", System.getProperty("gradle.user.home", "${System.getProperty("user.home")}/.gradle"),
                    "-Dorg.gradle.jvmargs=-Xmx1g -XX:ActiveProcessorCount=1").build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":generateNativeKitDesktopLauncher")?.outcome)
            assertEquals(TaskOutcome.SUCCESS, result.task(":generateNativeKitWindowsLauncher")?.outcome)
            assertEquals(TaskOutcome.SUCCESS, result.task(":generateNativeKitMacOSLauncher")?.outcome)
            assertTrue(File(root, "build/generated/nativekit/windows-launcher/NativeKitDesktopEntry.kt").readText().contains("NativeKitWindows.run(example.Demo()"))
            assertTrue(File(root, "build/generated/nativekit/macos-launcher/NativeKitDesktopEntry.kt").readText().contains("NativeKitMacOS.run(example.Demo()"))
            assertFalse(File(root, "src/mingwX64Main").exists())
            assertTrue(File(root, "build/generated/nativekit/desktop-launcher/NativeKitDesktopEntry.kt").isFile)
            assertFalse(File(root, "src/linuxX64Main").exists()); assertFalse(File(root, "src/linuxArm64Main").exists())
        } finally { root.deleteRecursively() }
    }
}
