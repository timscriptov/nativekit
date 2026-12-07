@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":io")); api(libs.coroutines)
        implementation(libs.serialization.json); implementation(libs.atomicfu)
        implementation(libs.kotlincrypto.sha2)
    }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    if (providers.gradleProperty("netBrowserTests").orNull == "true") {
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/wasmBrowserTest/kotlin")
        wasmJs { browser { testTask {
            inputs.dir(project.file("karma.config.d")).withPropertyName("netBrowserConfiguration")
            inputs.property("browserExecutable", providers.environmentVariable("CHROME_BIN").orElse("system"))
            inputs.property("httpFixture", providers.environmentVariable("NATIVEKIT_NET_TEST_URL").orElse(""))
            useKarma { useChromeHeadless() }
        } } }
    }
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val native = sourceSets.getByName("nativeMain")
        val posix = sourceSets.create("posixMain") { dependsOn(native) }
        targets.withType<KotlinNativeTarget>().configureEach {
            if (name != "mingwX64") compilations.getByName("main").defaultSourceSet.dependsOn(posix)
        }
    }
    if (providers.gradleProperty("netNativeTests").orNull == "true") {
        sourceSets.matching { it.name == "linuxX64Test" }.configureEach { kotlin.srcDir("src/nativeConformanceTest/kotlin") }
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
            for (name in listOf("NATIVEKIT_NET_TEST_URL", "NATIVEKIT_NET_TEST_TLS_URL", "NATIVEKIT_NET_TEST_CERT", "LD_LIBRARY_PATH", "XDG_DATA_HOME")) {
                providers.environmentVariable(name).orNull?.let { environment(name, it) }
            }
        }
    }
}
