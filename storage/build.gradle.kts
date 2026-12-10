@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies { api(project(":io")); implementation(libs.atomicfu) }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    if(providers.gradleProperty("storageRuntimeTests").orNull=="true") {
        sourceSets.commonTest.get().kotlin.srcDir("src/runtimeConformanceTest/kotlin")
        targets.findByName("wasmJs")?.let { wasmJs { browser { testTask { useKarma { useChromeHeadless() } } } } }
    }
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val posix=sourceSets.create("posixMain") { dependsOn(sourceSets.getByName("nativeMain")) }
        targets.withType<KotlinNativeTarget>().configureEach { if(name!="mingwX64")compilations.getByName("main").defaultSourceSet.dependsOn(posix) }
    }
}
