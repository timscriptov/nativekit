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
    if(providers.gradleProperty("textBrowserTests").orNull=="true") {
        sourceSets.getByName("wasmJsTest").kotlin.srcDirs("src/runtimeConformanceTest/kotlin","src/wasmFontTest/kotlin")
        wasmJs { browser { testTask {
            dependsOn(wasmResources)
            val resources=layout.buildDirectory.dir("wasm-resources/nativekit/text")
            inputs.dir(resources).withPropertyName("textBrowserRuntime")
            inputs.dir(project.file("karma.config.d")).withPropertyName("textBrowserTestConfiguration")
            environment("NATIVEKIT_TEXT_TEST_ASSETS",resources.get().asFile.absolutePath)
            environment("NATIVEKIT_FONT_DIRECTORY",project.file("src/resources/fonts").absolutePath)
            useKarma { useChromeHeadless() }
        } } }
    }
}
val fonts=tasks.register<Jar>("fontResourcesJar") { archiveClassifier.set("resources");from("src/resources") }
publishing.publications.withType<MavenPublication>().matching{it.name=="kotlinMultiplatform"}.configureEach{artifact(fonts)}

publishing.publications.withType<MavenPublication>().matching{it.name=="kotlinMultiplatform"}.configureEach{artifact(wasmResources)}
