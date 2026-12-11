@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.getByName("commonMain").dependencies { api(project(":text")); implementation(libs.coroutines) }
    sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val native = sourceSets.getByName("nativeMain")
        val posix = sourceSets.create("posixMain") { dependsOn(native) }
        targets.withType<KotlinNativeTarget>().configureEach {
            if (name != "mingwX64") compilations.getByName("main").defaultSourceSet.dependsOn(posix)
        }
    }
    if (providers.gradleProperty("wgpuTests").orNull == "true") {
        sourceSets.matching { it.name == "linuxX64Test" }.configureEach {
            kotlin.srcDir("src/gpuTest/kotlin")
            dependencies { implementation(libs.coroutines) }
        }
    }
    if (providers.gradleProperty("wgpuRuntimeTests").orNull == "true") {
        sourceSets.matching { it.name == "linuxX64Test" || it.name == "wasmJsTest" }.configureEach {
            kotlin.srcDir("src/runtimeConformanceTest/kotlin")
        }
        sourceSets.matching { it.name == "linuxX64Test" }.configureEach { kotlin.srcDir("src/nativeRuntimeTest/kotlin") }
        sourceSets.matching { it.name == "wasmJsTest" }.configureEach { kotlin.srcDir("src/browserRuntimeTest/kotlin") }
        if (targets.findByName("wasmJs") != null) wasmJs {
            browser { testTask { useKarma { useChromeHeadless() } } }
        }
    }
}

// SDK source artifacts compile the current Renderer; published clients consume this JAR.
apply(from = "renderer-browser-resources.gradle.kts")
publishing.publications.withType<MavenPublication>().matching { it.name == "kotlinMultiplatform" }.configureEach {
    artifact(tasks.named<Jar>("wasmResourcesJar"))
}
