@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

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
kotlin {
    targets.withType<KotlinNativeTarget>().configureEach {
        if (konanTarget.family.isAppleFamily) {
            compilations.getByName("main").defaultSourceSet.kotlin.srcDir("src/appleTargetMain/kotlin")
        }
    }
    val desktopTargets = targets.withType<KotlinNativeTarget>().filter {
        it.name.startsWith("linux") || it.name == "mingwX64"
    }
    if (desktopTargets.isNotEmpty()) {
        val desktop = sourceSets.maybeCreate("desktopMain").apply {
            dependsOn(sourceSets.getByName("nativeMain"))
        }
        sourceSets.matching { it.name == "linuxMain" }.configureEach { dependsOn(desktop) }
        desktopTargets.filter { it.name == "mingwX64" }.forEach { it.compilations.getByName("main").defaultSourceSet.dependsOn(desktop) }
    }
}
if (providers.gradleProperty("captureBrowserTests").orNull == "true") {
    kotlin.sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/wasmBrowserTest/kotlin")
    kotlin.wasmJs { browser { testTask {
        inputs.dir(project.file("karma.config.d")).withPropertyName("captureBrowserConfiguration")
        inputs.property("browserExecutable", providers.environmentVariable("CHROME_BIN").orElse("system"))
        useKarma { useChromeHeadless() }
    } } }
}
