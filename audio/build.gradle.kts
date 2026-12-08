@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":runtime-core")); api(project(":lifecycle")); api(libs.coroutines)
        implementation(libs.atomicfu); implementation(libs.serialization.json)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    sourceSets.commonTest.get().kotlin.srcDir("src/conformanceTest/kotlin")
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val native = sourceSets.getByName("nativeMain")
        val posix = sourceSets.create("posixMain") { dependsOn(native) }
        targets.withType<KotlinNativeTarget>().configureEach {
            if (name != "mingwX64") compilations.getByName("main").defaultSourceSet.dependsOn(posix)
        }
    }
    if (providers.gradleProperty("audioNativeTests").orNull == "true") {
        sourceSets.getByName("linuxX64Test").kotlin.srcDir("src/nativeConformanceTest/kotlin")
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
            for (name in listOf("LD_LIBRARY_PATH", "ALSA_CONFIG_PATH", "PULSE_SERVER", "NATIVEKIT_AUDIO_TEST_OUTPUT", "NATIVEKIT_AUDIO_TEST_INPUT"))
                providers.environmentVariable(name).orNull?.let { environment(name, it) }
        }
    }
    if (providers.gradleProperty("audioBrowserTests").orNull == "true") {
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/wasmBrowserTest/kotlin")
        wasmJs { browser { testTask {
            inputs.dir(project.file("karma.config.d")).withPropertyName("audioBrowserConfiguration")
            inputs.property("browserExecutable", providers.environmentVariable("CHROME_BIN").orElse("system"))
            useKarma { useChromeHeadless() }
        } } }
    }
    if (providers.gradleProperty("audioAutoplayTests").orNull == "true") {
        check(providers.gradleProperty("audioBrowserTests").orNull == "true") { "Autoplay tests require audioBrowserTests" }
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/wasmAutoplayTest/kotlin")
    }
}
