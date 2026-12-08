@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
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
    if (providers.gradleProperty("mediaBrowserTests").orNull == "true") {
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/wasmBrowserTest/kotlin")
        wasmJs { browser { testTask {
            inputs.dir(project.file("karma.config.d"));
            inputs.property("browserExecutable", providers.environmentVariable("CHROME_BIN").orElse("system"))
            useKarma { useChromeHeadless() }
        } } }
    }
}
