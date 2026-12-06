@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies { implementation(libs.coroutines) }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach {
        dependencies { implementation(libs.coroutines); implementation(libs.kotlinx.browser) }
    }
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val native = sourceSets.getByName("nativeMain")
        native.dependencies { implementation(libs.atomicfu) }
        val posix = sourceSets.create("posixMain") { dependsOn(native) }
        targets.withType<KotlinNativeTarget>().configureEach {
            if (name != "mingwX64") compilations.getByName("main").defaultSourceSet.dependsOn(posix)
        }
    }
    if (providers.gradleProperty("qrTests").orNull == "true") {
        sourceSets.matching { it.name == "linuxX64Test" }.configureEach { kotlin.srcDir("src/nativeCodecTest/kotlin") }
        sourceSets.matching { it.name == "linuxX64Test" }.configureEach { kotlin.srcDir("src/runtimeConformanceTest/kotlin") }
        sourceSets.matching { it.name == "wasmJsTest" }.configureEach { kotlin.srcDir("src/wasmCodecTest/kotlin") }
    }
    if (providers.gradleProperty("qrBrowserTests").orNull == "true") {
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/runtimeConformanceTest/kotlin")
        wasmJs { browser { testTask { useKarma { useChromeHeadless() } } } }
    }
}

evaluationDependsOn(":runtime")
val wasmArchive = project(":runtime").tasks.named("fetchQrWasmRuntime")
val unpackWasm = tasks.register<Sync>("unpackQrWasmResources") {
    dependsOn(wasmArchive)
    from(wasmArchive.map { zipTree(it.outputs.files.singleFile) })
    into(layout.buildDirectory.dir("wasm-resources"))
}
val resources = tasks.register<Jar>("qrResourcesJar") {
    dependsOn(unpackWasm)
    archiveClassifier.set("resources")
    from(unpackWasm)
}
publishing.publications.withType<MavenPublication>().matching { it.name == "kotlinMultiplatform" }.configureEach { artifact(resources) }
