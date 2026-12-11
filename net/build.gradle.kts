@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import java.io.File
import java.security.MessageDigest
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
            outputs.upToDateWhen { false }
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
        val supplied=providers.gradleProperty("netTestRuntime").orNull ?: error("netNativeTests requires -PnetTestRuntime=/absolute/path/to/fresh/libnativekit_runtime.so")
        val runtime=File(supplied)
        require(runtime.isAbsolute && runtime.name=="libnativekit_runtime.so") { "netTestRuntime must be an absolute path to the fresh combined runtime" }
        val expected=providers.gradleProperty("netTestRuntimeSha256").orNull ?: error("netNativeTests requires -PnetTestRuntimeSha256=<fresh-runtime-sha256>")
        require(expected.matches(Regex("[0-9a-f]{64}"))) { "netTestRuntimeSha256 must be lowercase SHA-256" }
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().matching { it.name=="linuxX64Test" }.configureEach {
            inputs.file(runtime).withPropertyName("freshNetRuntime").withPathSensitivity(PathSensitivity.NONE)
            inputs.property("freshNetRuntimeSha256",expected)
            outputs.upToDateWhen { false }
            doFirst {
                check(runtime.isFile && runtime.length()>0) { "Fresh network runtime is missing" }
                val digest=MessageDigest.getInstance("SHA-256")
                runtime.inputStream().buffered().use { input -> val bytes=ByteArray(65536);while(true){val n=input.read(bytes);if(n<0)break;digest.update(bytes,0,n)} }
                check(digest.digest().joinToString(""){"%02x".format(it)}==expected) { "Fresh network runtime SHA-256 mismatch" }
                environment("LD_PRELOAD",runtime.canonicalPath)
                environment("LD_LIBRARY_PATH",runtime.canonicalFile.parent)
                environment("NATIVEKIT_NET_EXPECTED_RUNTIME",runtime.canonicalPath)
            }
            for (name in listOf("NATIVEKIT_NET_TEST_URL", "NATIVEKIT_NET_TEST_TLS_URL", "NATIVEKIT_NET_TEST_CERT", "XDG_DATA_HOME")) {
                providers.environmentVariable(name).orNull?.let { environment(name, it) }
            }
        }
    }
}
