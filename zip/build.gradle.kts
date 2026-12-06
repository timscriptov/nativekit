@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies { api(project(":io")); implementation(libs.atomicfu) }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val native = sourceSets.getByName("nativeMain")
        val posix = sourceSets.create("posixMain") { dependsOn(native) }
        targets.withType<KotlinNativeTarget>().configureEach {
            if (name != "mingwX64") compilations.getByName("main").defaultSourceSet.dependsOn(posix)
        }
    }
    if (providers.gradleProperty("zipTests").orNull == "true") {
        sourceSets.matching { it.name == "linuxX64Test" }.configureEach { kotlin.srcDir("src/nativeArchiveTest/kotlin") }
    }
    if (providers.gradleProperty("zipBrowserTests").orNull == "true") {
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/wasmBrowserTest/kotlin")
        wasmJs { browser { testTask { useKarma { useChromeHeadless() } } } }
    }
}
