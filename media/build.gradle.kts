@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
apply(from = "browser-resources.gradle.kts")
val browserResources = tasks.named<Jar>("mediaResourcesJar")
publishing.publications.withType<MavenPublication>().matching { it.name == "kotlinMultiplatform" }.configureEach { artifact(browserResources) }
kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":io")); api(project(":audio")); implementation(libs.atomicfu); implementation(libs.serialization.json)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    sourceSets.commonTest.get().kotlin.srcDir("src/conformanceTest/kotlin")
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val native = sourceSets.getByName("nativeMain")
        val posix = sourceSets.create("posixMain") { dependsOn(native) }
        targets.withType<KotlinNativeTarget>().configureEach {
            if (name != "mingwX64") compilations.getByName("main").defaultSourceSet.dependsOn(posix)
        }
    }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    if (providers.gradleProperty("mediaNativeTests").orNull == "true") {
        sourceSets.getByName("linuxX64Test").kotlin.srcDir("src/nativeConformanceTest/kotlin")
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
            providers.environmentVariable("LD_LIBRARY_PATH").orNull?.let { environment("LD_LIBRARY_PATH", it) }
        }
    }
    if (providers.gradleProperty("mediaOpusTests").orNull == "true") {
        check(providers.gradleProperty("mediaNativeTests").orNull == "true") { "Opus integration tests require mediaNativeTests" }
        sourceSets.getByName("linuxX64Test").kotlin.srcDir("src/nativeOpusTest/kotlin")
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
            providers.environmentVariable("NATIVEKIT_OPUS_FIXTURES").orNull?.let { environment("NATIVEKIT_OPUS_FIXTURES",it) }
        }
    }
    if (providers.gradleProperty("mediaNativeVideoTests").orNull == "true") {
        check(providers.gradleProperty("mediaNativeTests").orNull == "true") { "Native video integration requires mediaNativeTests" }
        sourceSets.getByName("linuxX64Test").kotlin.srcDir("src/nativeVideoTest/kotlin")
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
            providers.environmentVariable("NATIVEKIT_VIDEO_FIXTURES").orNull?.let { environment("NATIVEKIT_VIDEO_FIXTURES",it) }
        }
    }
    if (providers.gradleProperty("mediaBrowserTests").orNull == "true") {
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/wasmBrowserTest/kotlin")
        wasmJs { browser { testTask {
            dependsOn(browserResources)
            val resources=layout.buildDirectory.dir("browser-resources/nativekit/media")
            inputs.dir(resources).withPropertyName("mediaBrowserDriver")
            environment("NATIVEKIT_MEDIA_TEST_ASSETS",resources.get().asFile.absolutePath)
            inputs.dir(project.file("karma.config.d"));
            inputs.property("browserExecutable", providers.environmentVariable("CHROME_BIN").orElse("system"))
            useKarma { useChromeHeadless() }
        } } }
    }
    if (providers.gradleProperty("mediaVideoTests").orNull == "true") {
        check(providers.gradleProperty("mediaBrowserTests").orNull == "true") { "Video browser integration requires mediaBrowserTests" }
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/videoBrowserTest/kotlin")
        tasks.withType<org.jetbrains.kotlin.gradle.targets.js.testing.KotlinJsTest>().configureEach {
            providers.environmentVariable("NATIVEKIT_VIDEO_FIXTURES").orNull?.let { environment("NATIVEKIT_VIDEO_FIXTURES",it) }
        }
    }
    if (providers.gradleProperty("mediaPlayerNativeTests").orNull == "true") {
        check(providers.gradleProperty("mediaNativeTests").orNull == "true")
        sourceSets.getByName("linuxX64Test").kotlin.srcDir("src/playerNativeConformanceTest/kotlin")
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
            for (name in listOf("ALSA_CONFIG_PATH", "PULSE_SERVER", "NATIVEKIT_AUDIO_TEST_OUTPUT", "NATIVEKIT_AUDIO_TEST_INPUT"))
                providers.environmentVariable(name).orNull?.let { environment(name,it) }
        }
    }
    if (providers.gradleProperty("mediaCaptureSkewTests").orNull == "true") {
        check(providers.gradleProperty("mediaNativeTests").orNull == "true")
        sourceSets.getByName("linuxX64Test").kotlin.srcDir("src/captureSkewTest/kotlin")
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
            for (name in listOf("ALSA_CONFIG_PATH", "NATIVEKIT_CAPTURE_SKEW_MP4"))
                providers.environmentVariable(name).orNull?.let { environment(name, it) }
        }
    }
    if (providers.gradleProperty("mediaPlayerBrowserTests").orNull == "true") {
        check(providers.gradleProperty("mediaBrowserTests").orNull == "true")
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/playerBrowserTest/kotlin")
    }
    if (providers.gradleProperty("mediaPlayerAutoplayTests").orNull == "true") {
        check(providers.gradleProperty("mediaPlayerBrowserTests").orNull == "true")
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/playerAutoplayTest/kotlin")
    }
}
