@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
extensions.extraProperties.set("nativekitWasmSpec", mapOf(
    "component" to "text", "crate" to "nativekit-text", "task" to "buildTextBrowserResources",
    "output" to "nativekit-text.wasm", "modules" to listOf("nativekit-text.mjs", "nativekit-text-engine.mjs"),
    "maxMemory" to 536870912L, "cargoProperty" to "nativekit.textCargoTargetDir",
    "directory" to "wasm-resources", "recipe" to "build.gradle.kts",
))
apply(from = rootProject.file("gradle/native-wasm-resources.gradle.kts"))
val buildTextResources = tasks.named("buildTextBrowserResources")
val wasmResources = tasks.register<Jar>("wasmResourcesJar") {
    dependsOn(buildTextResources)
    archiveClassifier.set("wasm-resources"); isPreserveFileTimestamps = false; isReproducibleFileOrder = true
    from(layout.buildDirectory.dir("wasm-resources"))
}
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
}
val fonts=tasks.register<Jar>("fontResourcesJar") { archiveClassifier.set("resources");from("src/resources") }
publishing.publications.withType<MavenPublication>().matching{it.name=="kotlinMultiplatform"}.configureEach{artifact(fonts)}

publishing.publications.withType<MavenPublication>().matching{it.name=="kotlinMultiplatform"}.configureEach{artifact(wasmResources)}

apply(from = project.file("browser-runtime-gate.gradle.kts"))
