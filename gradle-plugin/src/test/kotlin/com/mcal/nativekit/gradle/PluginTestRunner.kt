package com.mcal.nativekit.gradle

import org.gradle.testkit.runner.GradleRunner
import java.io.File

/**
 * One budget for every nested test build, independent of the outer Gradle JVM's heap.
 * Identical JVM arguments allow serial fixtures to reuse one bounded daemon. The short
 * idle timeout releases it after the suite; the user home retains offline artifact caches.
 */
internal fun pluginTestRunner(project: File, vararg tasksAndOptions: String): GradleRunner =
    GradleRunner.create().withProjectDir(project).withPluginClasspath()
        .withTestKitDir(File(System.getProperty("nativekit.testKitDir", File("build/test-kit").absolutePath)))
        .withArguments(
            tasksAndOptions.toList() + listOf(
                "--max-workers=1", "--no-parallel", "--stacktrace",
                "--gradle-user-home", System.getProperty("gradle.user.home", "${System.getProperty("user.home")}/.gradle"),
                "-Dorg.gradle.jvmargs=-Xmx512m -XX:MaxMetaspaceSize=256m -XX:ActiveProcessorCount=2",
                "-Dorg.gradle.daemon.idletimeout=10000",
            ),
        )
