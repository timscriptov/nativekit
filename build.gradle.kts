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

// SDK builds use the compiler produced from this checkout, without a published compiler artifact.
val uiCompilerProjects = setOf("ui", "ui-renderer", "platform", "devtools", "image-editor", "image-ui", "webview", "browser")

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
            if (project.name in uiCompilerProjects || project.name == "ui-api-contract") {
                if (project.name in uiCompilerProjects) {
                    sourceSets.configureEach { languageSettings.optIn("com.mcal.ui.InternalUiApi") }
                }
                val compilerJar = rootProject.project(":ui-compiler").layout.buildDirectory
                    .file("libs/ui-compiler-${rootProject.version}.jar")
                targets.configureEach {
                    compilations.configureEach {
                        compileTaskProvider.configure {
                            dependsOn(":ui-compiler:jar")
                            inputs.file(compilerJar).withPropertyName("nativekitUiCompiler")
                                .withPathSensitivity(PathSensitivity.NONE)
                            compilerOptions.freeCompilerArgs.addAll(compilerJar.map { file ->
                                listOf("-Xplugin=${file.asFile.absolutePath}",
                                    "-P", "plugin:com.mcal.nativekit.ui.compiler:source-root=${project.projectDir.canonicalPath}",
                                    "-P", "plugin:com.mcal.nativekit.ui.compiler:module-key=${project.group}:${project.name}")
                            })
                        }
                    }
                }
            }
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

selected.forEach { target ->
    val suffix = target.replaceFirstChar(Char::uppercaseChar)
    val compileSdk = tasks.register("nkCompile$suffix") {
        group = "nativekit"
        description = "Compile SDK libraries for $target"
    }
    gradle.projectsEvaluated {
        val taskName = "compileKotlin$suffix"
        val expected = subprojects.filter { project ->
            project.name != "ui-api-contract" &&
                project.plugins.hasPlugin("org.jetbrains.kotlin.multiplatform") &&
                (project.name != "browser" || target == "wasmJs")
        }
        check(expected.isNotEmpty()) { "No NativeKit modules found for $target" }
        compileSdk.configure {
            dependsOn(expected.map { project -> project.tasks.named(taskName) })
        }
    }
}
