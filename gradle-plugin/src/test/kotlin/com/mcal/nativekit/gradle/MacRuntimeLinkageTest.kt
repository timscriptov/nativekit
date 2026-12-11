package com.mcal.nativekit.gradle

import org.gradle.testkit.runner.TaskOutcome
import java.io.File
import java.nio.file.Files
import kotlin.test.*

class MacRuntimeLinkageTest {
    private fun linkerTokens(arguments: List<String>): List<String> {
        assertEquals(0, arguments.size % 2)
        return arguments.chunked(2).map {
            assertEquals("-linker-option", it[0])
            it[1]
        }
    }

    @Test fun macDylibIsNeededAndBothRootSymbolsAreRequiredWithoutSplittingPaths() {
        val dylib = File(System.getProperty("java.io.tmpdir"), "SDK output, staged/Frameworks/libnativekit_runtime.dylib").absoluteFile
        assertEquals(listOf("-needed_library", dylib.path,
            "-u", "_nk_runtime_lookup", "-u", "_nk_runtime_abi_version"),
            linkerTokens(macRuntimeCompilerArguments(dylib)))
        assertFailsWith<IllegalArgumentException> { macRuntimeCompilerArguments(File("relative/libnativekit_runtime.dylib")) }
    }

    @Test fun iosKeepsStaticRootAndProcessExportsWithoutSplittingPaths() {
        val archive = File(System.getProperty("java.io.tmpdir"), "SDK output, staged/lib/libnativekit_runtime.a").absoluteFile
        assertEquals(listOf("-force_load", archive.path,
            "-u", "_nk_runtime_lookup", "-u", "_nk_runtime_abi_version",
            "-exported_symbol", "_nk_runtime_lookup", "-exported_symbol", "_nk_runtime_abi_version"),
            linkerTokens(iosRuntimeCompilerArguments(archive)))
        assertFailsWith<IllegalArgumentException> { iosRuntimeCompilerArguments(File("relative/libnativekit_runtime.a")) }
    }

    @Test fun acceptsRelocatableInstallNamesInThinAndEveryUniversalSlice() {
        validateMacRuntimeInstallNames("/stage/Root.dylib:\n$MAC_RUNTIME_INSTALL_NAME\n")
        validateMacRuntimeInstallNames("""
            /stage/Root.dylib (architecture arm64):
            $MAC_RUNTIME_INSTALL_NAME
            /stage/Root.dylib (architecture x86_64):
            $MAC_RUNTIME_INSTALL_NAME
        """.trimIndent())
    }

    @Test fun rejectsMissingAbsoluteWrongAndMixedSliceInstallNames() {
        for (output in listOf("", "/stage/Root.dylib:\n",
            "/stage/Root.dylib:\n/build/libnativekit_runtime.dylib\n",
            "/stage/Root.dylib:\n@rpath/other.dylib\n",
            "/stage/Root.dylib (architecture arm64):\n$MAC_RUNTIME_INSTALL_NAME\n" +
                "/stage/Root.dylib (architecture x86_64):\n/build/libnativekit_runtime.dylib\n")) {
            assertFailsWith<IllegalStateException>(output) { validateMacRuntimeInstallNames(output) }
        }
    }

    @Test fun requiresDefinedExactRootExports() {
        validateMacRuntimeExports("_nk_runtime_lookup\n_nk_runtime_abi_version\n_nk_text_layout\n")
        for (output in listOf("", "_nk_runtime_lookup\n", "_nk_runtime_abi_version\n", "nk_runtime_lookup\nnk_runtime_abi_version\n")) {
            assertFailsWith<IllegalStateException> { validateMacRuntimeExports(output) }
        }
    }

    /** Inspects generated link tasks only: does not download runtime archives, execute ld, or claim Mac execution. */
    @Test fun allAppleLinkTasksUseLazyStagedPathsAndPreserveBundleSigningDependencies() {
        val root = Files.createTempDirectory("nativekit-mac linkage, ").toFile()
        try {
            File(root, "settings.gradle.kts").writeText("pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }; rootProject.name = \"nativekit-mac-linkage\"")
            File(root, "build.gradle.kts").writeText("""
                plugins { id("com.mcal.nativekit.desktop"); id("com.mcal.nativekit.apple") }
                nativekit { applicationFactory.set("example.Demo") }
                configurations.configureEach {
                    incoming.beforeResolve { error("Link contract inspection must not resolve artifacts: " + name) }
                }
                // Set after plugin application: eagerly captured build paths would point to the wrong directory.
                layout.buildDirectory.set(layout.projectDirectory.dir("relocated build, output"))
                var checkedBeforeStaging = false
                gradle.projectsEvaluated {
                    val mpp = project.extensions.getByType(org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension::class.java)
                    for (name in listOf("macosArm64", "macosX64", "iosArm64", "iosSimulatorArm64")) {
                        val mac = name.startsWith("macos")
                        val capital = name.replaceFirstChar(Char::uppercaseChar)
                        val stagingName = if (mac) "prepareNativeKitDesktopResources" + capital else "prepareNativeKitAppleResources" + capital
                        check(!tasks.getByName(stagingName).state.executed)
                        val expected = layout.buildDirectory.file(if (mac)
                            "generated/nativekit/desktop-resources/" + name + "/Frameworks/libnativekit_runtime.dylib"
                            else "generated/nativekit/apple-resources/" + name + "/lib/libnativekit_runtime.a").get().asFile
                        check(!expected.exists())
                        val target = mpp.targets.getByName(name) as org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
                        for (app in target.binaries.filterIsInstance<org.jetbrains.kotlin.gradle.plugin.mpp.Executable>()) {
                            // Configuration reads must work while the producer has never run and no Root file exists.
                            val args = app.linkTaskProvider.get().toolOptions.freeCompilerArgs.get()
                            check(args.windowed(2).contains(listOf("-linker-option", expected.absolutePath)))
                        }
                    }
                    checkedBeforeStaging = true
                }
                tasks.register("inspectAppleRuntimeLinkage") {
                    doLast {
                        check(checkedBeforeStaging)
                        val mpp = project.extensions.getByType(org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension::class.java)
                        for (name in listOf("macosArm64", "macosX64", "iosArm64", "iosSimulatorArm64")) {
                            val mac = name.startsWith("macos")
                            val capital = name.replaceFirstChar(Char::uppercaseChar)
                            val target = mpp.targets.getByName(name) as org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
                            val apps = target.binaries.filterIsInstance<org.jetbrains.kotlin.gradle.plugin.mpp.Executable>()
                            check(apps.size == 2)
                            val stagingName = if (mac) "prepareNativeKitDesktopResources" + capital else "prepareNativeKitAppleResources" + capital
                            val staging = tasks.getByName(stagingName)
                            val expected = layout.buildDirectory.file(if (mac)
                                "generated/nativekit/desktop-resources/" + name + "/Frameworks/libnativekit_runtime.dylib"
                                else "generated/nativekit/apple-resources/" + name + "/lib/libnativekit_runtime.a").get().asFile.absolutePath
                            for (app in apps) {
                                val link = app.linkTaskProvider.get()
                                val args = link.toolOptions.freeCompilerArgs.get()
                                val tokens = args.windowed(2).filter { it[0] == "-linker-option" }.map { it[1] }
                                check(tokens.windowed(2).contains(listOf(if (mac) "-needed_library" else "-force_load", expected)))
                                check(tokens.windowed(2).contains(listOf("-u", "_nk_runtime_lookup")))
                                check(tokens.windowed(2).contains(listOf("-u", "_nk_runtime_abi_version")))
                                check(tokens.none { it.startsWith("-Wl,") || it == "-weak_library" })
                                check(link.dependsOn.any { it is org.gradle.api.tasks.TaskProvider<*> && it.name == stagingName })
                                if (mac) {
                                    val verifyName = "verifyNativeKitMacRuntime" + capital
                                    val verify = tasks.getByName(verifyName) as com.mcal.nativekit.gradle.VerifyMacRuntimeLinkage
                                    check(link.dependsOn.any { it is org.gradle.api.tasks.TaskProvider<*> && it.name == verifyName })
                                    check(verify.runtime.locationOnly.get().asFile.absolutePath == expected)
                                    check(verify.dependsOn.any { it is org.gradle.api.tasks.TaskProvider<*> && it.name == stagingName })
                                    check(app.linkerOpts.windowed(2).contains(listOf("-rpath", "@executable_path/../Frameworks")))
                                } else {
                                    check(tokens.windowed(2).contains(listOf("-exported_symbol", "_nk_runtime_lookup")))
                                    check(tokens.windowed(2).contains(listOf("-exported_symbol", "_nk_runtime_abi_version")))
                                }
                                val variant = app.buildType.name.lowercase().replaceFirstChar(Char::uppercaseChar)
                                val unsigned = tasks.getByName("assembleNativeKit" + capital + variant + "Unsigned") as com.mcal.nativekit.gradle.AssembleAppleBundle
                                val sign = tasks.getByName("signNativeKit" + capital + variant) as com.mcal.nativekit.gradle.SignAppleBundle
                                check(unsigned.dependsOn.any { it is org.gradle.api.tasks.TaskProvider<*> && it.name == link.name })
                                check(unsigned.dependsOn.any { it is org.gradle.api.tasks.TaskProvider<*> && it.name == staging.name })
                                check(sign.unsignedBundle.get().asFile == unsigned.bundle.get().asFile)
                                check(sign.dependsOn.any { it is org.gradle.api.tasks.TaskProvider<*> && it.name == unsigned.name })
                            }
                        }
                    }
                }
            """.trimIndent())
            val result = pluginTestRunner(root, "inspectAppleRuntimeLinkage").build()
            assertEquals(TaskOutcome.SUCCESS, result.task(":inspectAppleRuntimeLinkage")?.outcome)
        } finally { root.deleteRecursively() }
    }
}
