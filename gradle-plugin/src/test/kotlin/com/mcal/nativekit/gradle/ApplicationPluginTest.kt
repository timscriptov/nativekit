package com.mcal.nativekit.gradle

import org.gradle.testkit.runner.GradleRunner
import org.gradle.testkit.runner.TaskOutcome
import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class ApplicationPluginTest {
    @Test fun applicationConfiguresAndGeneratesItsLauncherWithoutApplicationPlatformSources() {
        val sdk = listOfNotNull(System.getenv("ANDROID_HOME"), System.getenv("ANDROID_SDK_ROOT"),
            "${System.getProperty("user.home")}/Android/Sdk").map(::File)
            .firstOrNull { File(it, "platforms/android-36/android.jar").isFile }
        assumeTrue("Android SDK 36 is required for application plugin integration", sdk != null)
        val root = Files.createTempDirectory("nativekit-application-plugin-").toFile()
        try {
            File(root, "local.properties").writeText("sdk.dir=${sdk!!.absolutePath.replace("\\", "\\\\")}\n")
            File(root, "settings.gradle.kts").writeText("""
                pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
                dependencyResolutionManagement {
                    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
                    repositories { google(); mavenCentral(); maven("https://jitpack.io") }
                }
                rootProject.name = "nativekit-application-test"
            """.trimIndent())
            File(root, "build.gradle.kts").writeText("""
                plugins { id("com.mcal.nativekit.application"); id("com.mcal.nativekit.browser") }
                nativekit {
                    applicationFactory.set("example.DemoApplication")
                    applicationId.set("example.nativekit.demo")
                    label.set("NativeKit demo")
                    androidAbis.set(setOf("arm64-v8a"))
                }
            """.trimIndent())
            File(root, "src/commonMain/kotlin/example/DemoApplication.kt").apply {
                parentFile.mkdirs()
                writeText("""
                    package example
                    class DemoApplication : com.mcal.platform.NativeKitApplication {
                        override fun create(window: com.mcal.platform.ApplicationWindow) {
                            window.setContent { Text("One application API") }
                        }
                    }
                """.trimIndent())
            }
            val result = GradleRunner.create().withProjectDir(root).withPluginClasspath()
                .withArguments("generateNativeKitAndroidLauncher", "generateNativeKitBrowserLauncher", "--max-workers=1", "--stacktrace",
                    "--gradle-user-home", System.getProperty("gradle.user.home", "${System.getProperty("user.home")}/.gradle"),
                    "-Dorg.gradle.jvmargs=-Xmx1g -XX:ActiveProcessorCount=1")
                .build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":generateNativeKitAndroidLauncher")?.outcome)
            assertEquals(TaskOutcome.SUCCESS, result.task(":generateNativeKitBrowserLauncher")?.outcome)
            assertTrue(File(root, "build/generated/nativekit/launcher/kotlin/NativeKitAndroidEntry.kt").isFile)
            assertTrue(File(root, "build/generated/nativekit/launcher/AndroidManifest.xml").isFile)
            assertFalse(File(root, "src/androidNativeMain").exists())
        } finally { root.deleteRecursively() }
    }
}
