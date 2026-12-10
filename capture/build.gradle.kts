@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies {
    api(libs.coroutines)
    implementation(libs.atomicfu)
    api(project(":lifecycle"))
    api(project(":runtime-core"))
    api(project(":io"))
}
kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
kotlin.sourceSets.matching { it.name == "wasmJsMain" }.configureEach {
    dependencies { implementation(libs.kotlinx.browser) }
}
if (providers.gradleProperty("captureBrowserTests").orNull == "true") {
    kotlin.sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/wasmBrowserTest/kotlin")
    kotlin.wasmJs { browser { testTask {
        inputs.dir(project.file("karma.config.d")).withPropertyName("captureBrowserConfiguration")
        inputs.property("browserExecutable", providers.environmentVariable("CHROME_BIN").orElse("system"))
        useKarma { useChromeHeadless() }
    } } }
}
