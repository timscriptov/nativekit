@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies { api(project(":runtime-core")); api(libs.coroutines) }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach {
        dependencies { implementation(libs.kotlinx.browser) }
    }
    // DIR and mode_t differ between Unix families and cannot share cinterop metadata.
    // Compile the same private implementation within each compatible family instead.
    sourceSets.matching { it.name in setOf("linuxMain", "androidNativeMain", "appleMain") }.configureEach {
        kotlin.srcDir("src/unixMain/kotlin")
    }
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val native = sourceSets.getByName("nativeMain")
        val posix = sourceSets.create("posixMain") { dependsOn(native) }
        targets.withType<KotlinNativeTarget>().configureEach {
            if (name != "mingwX64") {
                compilations.getByName("main").defaultSourceSet.dependsOn(posix)
                compilations.getByName("main").defaultSourceSet.kotlin.srcDir("src/unixTargetMain/kotlin")
            }
        }
    }
    if (providers.gradleProperty("ioBrowserTests").orNull == "true") {
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/wasmBrowserTest/kotlin")
        wasmJs { browser { testTask { useKarma { useChromeHeadless() } } } }
    }
}
