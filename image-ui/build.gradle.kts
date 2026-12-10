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
        wasmJs { browser { testTask { useKarma { useChromeHeadless() } } } }
    }
}
