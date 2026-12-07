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
        wasmJs { browser { testTask { useKarma { useChromeHeadless() } } } }
    }
}
