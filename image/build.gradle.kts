@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
apply(from = "browser-resources.gradle.kts")
val browserResources = tasks.named<Jar>("imageResourcesJar")
publishing.publications.withType<MavenPublication>().matching { it.name == "kotlinMultiplatform" }.configureEach { artifact(browserResources) }
kotlin.sourceSets.getByName("commonMain").dependencies {
    api(project(":assets")); api(project(":runtime-core")); api(libs.coroutines)
}
kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
kotlin {
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val posix = sourceSets.create("posixMain") { dependsOn(sourceSets.getByName("nativeMain")) }
        targets.withType<KotlinNativeTarget>().configureEach {
            if (name != "mingwX64") compilations.getByName("main").defaultSourceSet.dependsOn(posix)
        }
    }
    if (providers.gradleProperty("imageRuntimeTests").orNull == "true") {
        sourceSets.commonTest.get().kotlin.srcDir("src/runtimeConformanceTest/kotlin")
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
            for (name in listOf("NATIVEKIT_RUNTIME_LIBRARY", "NATIVEKIT_IMAGE_LIBRARY"))
                providers.environmentVariable(name).orNull?.let { environment(name, it) }
        }
        targets.findByName("wasmJs")?.let {
            wasmJs { browser { testTask {
                dependsOn(browserResources)
                val resources=layout.buildDirectory.dir("browser-resources/nativekit/image")
                inputs.dir(resources).withPropertyName("imageBrowserRuntime")
                inputs.dir(project.file("karma.config.d")).withPropertyName("imageBrowserTestConfiguration")
                environment("NATIVEKIT_IMAGE_TEST_ASSETS",resources.get().asFile.absolutePath)
                useKarma { useChromeHeadless() }
            } } }
        }
    }
}
