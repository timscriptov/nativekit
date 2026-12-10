@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":ui")); api(project(":image")); api(project(":ui-renderer"))
        implementation(libs.atomicfu);implementation(libs.kotlincrypto.sha2)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test);implementation(project(":rhi")) }
    if(providers.gradleProperty("imageUiRuntimeTests").orNull=="true") {
        sourceSets.commonTest.get().kotlin.srcDir("src/runtimeConformanceTest/kotlin")
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
            for(name in listOf("NATIVEKIT_RUNTIME_LIBRARY","NATIVEKIT_IMAGE_LIBRARY"))
                providers.environmentVariable(name).orNull?.let{environment(name,it)}
        }
        targets.findByName("wasmJs")?.let {
            evaluationDependsOn(":image")
            val resources=rootProject.project(":image").tasks.named("imageResourcesJar")
            val assets=rootProject.project(":image").layout.buildDirectory.dir("browser-resources/nativekit/image")
            wasmJs { browser { testTask {
                dependsOn(resources)
                inputs.dir(assets).withPropertyName("imageUiBrowserRuntime")
                inputs.dir(project.file("karma.config.d")).withPropertyName("imageUiBrowserTestConfiguration")
                environment("NATIVEKIT_IMAGE_TEST_ASSETS",assets.get().asFile.absolutePath)
                useKarma { useChromeHeadless() }
            } } }
        }
    }
}
