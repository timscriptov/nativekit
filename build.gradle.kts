@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.gradle.api.publish.maven.MavenPublication

plugins {
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}

val supported = setOf("linuxX64", "linuxArm64", "androidNativeArm64", "androidNativeX64",
    "iosArm64", "iosSimulatorArm64", "macosArm64", "macosX64", "mingwX64", "wasmJs")
val requested = providers.gradleProperty("devTarget").orElse("linuxX64").get().split(',').map(String::trim).toSet()
require(requested.isNotEmpty() && requested.all { it in supported || it == "all" }) {
    "devTarget must contain supported Kotlin/Native targets, wasmJs, or all"
}
val selected = if ("all" in requested) supported else requested

allprojects {
    group = "com.github.timscriptov.nativekit"
    version = providers.gradleProperty("releaseVersion").orElse(providers.environmentVariable("VERSION")).orElse("0.1.0-SNAPSHOT").get()
}

subprojects {
    apply(plugin = "maven-publish")
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<KotlinMultiplatformExtension> {
            val moduleTargets = if (project.name == "browser") selected.filter { it == "wasmJs" } else selected.toList()
            moduleTargets.forEach { target ->
                when (target) {
                    "linuxX64" -> linuxX64()
                    "linuxArm64" -> linuxArm64()
                    "androidNativeArm64" -> androidNativeArm64()
                    "androidNativeX64" -> androidNativeX64()
                    "iosArm64" -> iosArm64()
                    "iosSimulatorArm64" -> iosSimulatorArm64()
                    "macosArm64" -> macosArm64()
                    "macosX64" -> macosX64()
                    "mingwX64" -> mingwX64()
                    "wasmJs" -> wasmJs { browser(); nodejs() }
                }
            }
            applyDefaultHierarchyTemplate()
            sourceSets.getByName("commonTest").dependencies { implementation(kotlin("test")) }
            targets.withType<KotlinNativeTarget>().configureEach {
                compilations.configureEach { compilerOptions.options.optIn.add("kotlinx.cinterop.ExperimentalForeignApi") }
            }
        }
    }
    extensions.configure<PublishingExtension> {
        publications.withType<MavenPublication>().configureEach {
            pom {
                name.set("NativeKit ${project.name}")
                description.set("Kotlin/Native and Kotlin/Wasm application libraries")
                url.set("https://github.com/timscriptov/nativekit")
                licenses { license { name.set("MIT License"); url.set("https://opensource.org/license/mit") } }
                scm { url.set("https://github.com/timscriptov/nativekit"); connection.set("scm:git:https://github.com/timscriptov/nativekit.git") }
            }
        }
    }
}
