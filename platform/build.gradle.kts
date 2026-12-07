@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().matching {
        it.name == "linuxX64" || it.name == "linuxArm64"
    }.configureEach {
        compilations.getByName("main").cinterops.create("sdl2") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/sdl2.def"))
            includeDirs(project.file("src/nativeInterop/include"))
        }
    }
    sourceSets.getByName("commonMain").dependencies {
        api(project(":ui-renderer"))
        api(project(":lifecycle"))
        api(project(":io"))
        api(project(":capture"))
        api(libs.coroutines)
    }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
    if (providers.gradleProperty("linuxHostTests").orNull == "true" && targets.findByName("linuxX64") != null) {
        sourceSets.getByName("linuxX64Test").kotlin.srcDir("src/linuxHostTest/kotlin")
        val assets = layout.buildDirectory.dir("linux-test-assets")
        val prepareAssets = tasks.register<Sync>("prepareLinuxHostTestResources") {
            dependsOn(":runtime:fetchLinuxX64Runtime")
            into(assets)
            from(providers.provider { rootProject.project(":runtime").tasks.getByName("fetchLinuxX64Runtime")
                .outputs.files.files.map { rootProject.zipTree(it) } })
            from(rootProject.layout.projectDirectory.dir("text/src/resources"))
        }
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
            dependsOn(prepareAssets)
            environment("NATIVEKIT_LINUX_TEST_ASSETS", assets.get().asFile.absolutePath)
            inputs.dir(assets).withPropertyName("linuxHostAssets")
        }
    }
    if (providers.gradleProperty("browserHostTests").orNull == "true" && targets.findByName("wasmJs") != null) {
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/browserHostTest/kotlin")
        val assets = layout.buildDirectory.dir("browser-test-assets")
        val prepareAssets = tasks.register<Sync>("prepareBrowserHostTestResources") {
            dependsOn(":runtime:fetchTextWasmRuntime", ":runtime:fetchRendererWasmRuntime")
            into(assets)
            from(providers.provider {
                listOf("fetchTextWasmRuntime", "fetchRendererWasmRuntime").flatMap { name ->
                    rootProject.project(":runtime").tasks.getByName(name).outputs.files.files.map { rootProject.zipTree(it) }
                }
            })
            from(rootProject.layout.projectDirectory.dir("text/src/resources"))
        }
        wasmJs { browser { testTask {
            dependsOn(prepareAssets)
            inputs.dir(assets).withPropertyName("browserHostRuntimeResources")
            inputs.dir(project.file("karma.config.d")).withPropertyName("browserHostConfiguration")
            inputs.property("browserExecutable", providers.environmentVariable("CHROME_BIN").orElse("system"))
            environment("NATIVEKIT_HOST_TEST_ASSETS", assets.get().asFile.absolutePath)
            useKarma { useChromeHeadless() }
        } } }
    }
}
