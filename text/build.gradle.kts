@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies { implementation(libs.coroutines); implementation(libs.serialization.json) }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    sourceSets.matching{it.name=="wasmJsMain"}.configureEach{dependencies{implementation(libs.kotlinx.browser)}}
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val native=sourceSets.getByName("nativeMain")
        val posix=sourceSets.create("posixMain") { dependsOn(native) }
        targets.withType<KotlinNativeTarget>().configureEach {
            if(name!="mingwX64")compilations.getByName("main").defaultSourceSet.dependsOn(posix)
        }
    }
    if(providers.gradleProperty("textTests").orNull=="true")sourceSets.matching{it.name=="linuxX64Test"}.configureEach{kotlin.srcDir("src/fontTest/kotlin")}
    if(providers.gradleProperty("textTests").orNull=="true")sourceSets.matching{it.name=="linuxX64Test"}.configureEach{kotlin.srcDir("src/runtimeConformanceTest/kotlin")}
    if(providers.gradleProperty("textBrowserTests").orNull=="true") {
        sourceSets.getByName("wasmJsTest").kotlin.srcDirs("src/runtimeConformanceTest/kotlin","src/wasmFontTest/kotlin")
        wasmJs { browser { testTask { useKarma { useChromeHeadless() } } } }
    }
}
val fonts=tasks.register<Jar>("fontResourcesJar") { archiveClassifier.set("resources");from("src/resources") }
publishing.publications.withType<MavenPublication>().matching{it.name=="kotlinMultiplatform"}.configureEach{artifact(fonts)}

evaluationDependsOn(":runtime")
val wasmArchive=project(":runtime").tasks.named("fetchTextWasmRuntime")
val unpackWasm=tasks.register<Sync>("unpackTextWasmResources") {
    dependsOn(wasmArchive)
    from(wasmArchive.map { zipTree(it.outputs.files.singleFile) })
    into(layout.buildDirectory.dir("wasm-resources"))
}
val wasmResources=tasks.register<Jar>("wasmResourcesJar") {
    dependsOn(unpackWasm)
    archiveClassifier.set("wasm-resources")
    from(unpackWasm)
}
publishing.publications.withType<MavenPublication>().matching{it.name=="kotlinMultiplatform"}.configureEach{artifact(wasmResources)}
