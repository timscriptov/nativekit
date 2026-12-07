@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.getByName("commonMain").dependencies {
        api(project(":ui-renderer"))
        api(project(":lifecycle"))
        api(project(":io"))
        api(project(":capture"))
        api(libs.coroutines)
    }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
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
