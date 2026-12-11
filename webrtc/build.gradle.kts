@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import java.security.MessageDigest
import java.util.zip.ZipFile
plugins { alias(libs.plugins.kotlin.multiplatform) }
val browserResources = tasks.register<Jar>("webrtcResourcesJar") {
    archiveClassifier.set("resources")
    isPreserveFileTimestamps=false; isReproducibleFileOrder=true
    from("src/wasmJsMain/resources")
}
publishing.publications.withType<MavenPublication>().matching { it.name == "kotlinMultiplatform" }.configureEach { artifact(browserResources) }
kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":runtime-core")); api(project(":audio")); api(project(":capture"))
        api(libs.coroutines); implementation(libs.atomicfu); implementation(libs.serialization.json)
    }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    if(targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val posix=sourceSets.create("posixMain") { dependsOn(sourceSets.getByName("nativeMain")) }
        targets.withType<KotlinNativeTarget>().configureEach { if(name!="mingwX64")compilations.getByName("main").defaultSourceSet.dependsOn(posix) }
    }
}

// Real public runtime suites are opt-in and fail if any required test is missing/skipped.
val rtcNativeGate = providers.gradleProperty("webrtcNativeTests").orNull == "true"
val rtcBrowserGate = providers.gradleProperty("webrtcBrowserTests").orNull == "true"
fun rtcSha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
fun rtcFileSha(file: java.io.File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input -> val buffer = ByteArray(65536); while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) } }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
fun verifyRtcReport(taskName: String) {
    val execution = tasks.named(taskName).get().state
    check(execution.executed && !execution.skipped && execution.failure == null) { "WebRTC gate requires a fresh executed test task; cached, skipped or excluded suites are not success" }
    val directory = layout.buildDirectory.dir("test-results/$taskName").get().asFile
    val expected = setOf("sdpIcePcmRgbaRestartAndJoinedClose", "parentCancellationStopsLiveMediaAndFreshRuntimeReopens",
        "decodedReceiveModeCreatesReceiveOnlyOfferWithinBackendCodecs", "rtpReceiveModePreservesOfferOrIsTypedUnavailable")
    val found = mutableSetOf<String>()
    val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
        setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        setFeature("http://xml.org/sax/features/external-general-entities", false)
        setFeature("http://xml.org/sax/features/external-parameter-entities", false)
    }.newDocumentBuilder()
    directory.listFiles { file -> file.extension == "xml" }?.forEach { file ->
        val cases = parser.parse(file).getElementsByTagName("testcase")
        for (index in 0 until cases.length) {
            val node = cases.item(index) as org.w3c.dom.Element
            if (!node.getAttribute("classname").contains("WebRtcRuntimeConformanceTest")) continue
            val name = expected.firstOrNull { node.getAttribute("name").startsWith(it) } ?: continue
            check(node.getElementsByTagName("failure").length == 0 && node.getElementsByTagName("error").length == 0 && node.getElementsByTagName("skipped").length == 0) {
                "WebRTC runtime conformance case failed or skipped; inspect the sanitized test report"
            }
            found += name
        }
    }
    check(found == expected) { "WebRTC runtime gate did not execute all required conformance cases ($taskName); stale, empty or filtered reports are not success" }
}
if (rtcNativeGate) {
    check(kotlin.targets.findByName("linuxX64") != null) { "webrtcNativeTests requires the linuxX64 target" }
    kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
    kotlin.sourceSets.getByName("linuxX64Test").kotlin.srcDirs("src/runtimeConformanceTest/kotlin", "src/nativeRuntimeTest/kotlin")
    tasks.named<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>("linuxX64Test") {
        outputs.upToDateWhen { false }
        doFirst {
            val path = providers.gradleProperty("webrtcTestRuntime").orNull
                ?: error("webrtcNativeTests requires -PwebrtcTestRuntime=/absolute/path/to/fresh/libnativekit_runtime.so")
            val runtime = project.file(path).canonicalFile
            check(runtime.isFile && runtime.length() > 0) { "Fresh native WebRTC runtime is missing" }
            val expected = providers.gradleProperty("webrtcTestRuntimeSha256").orNull
                ?: error("webrtcNativeTests requires -PwebrtcTestRuntimeSha256=<fresh-runtime-sha256>")
            val actual = rtcFileSha(runtime)
            check(expected.equals(actual, true)) { "Fresh WebRTC runtime SHA-256 mismatch" }
            environment("LD_PRELOAD", runtime.absolutePath)
            environment("NATIVEKIT_WEBRTC_TEST_RUNTIME", runtime.absolutePath)
            environment("NATIVEKIT_WEBRTC_TEST_RUNTIME_SHA256", actual)
            providers.environmentVariable("LD_LIBRARY_PATH").orNull?.let { environment("LD_LIBRARY_PATH", it) }
            project.delete(layout.buildDirectory.dir("test-results/linuxX64Test"))
        }
    }
}
val rtcBrowserAssets = tasks.register<Sync>("stageWebRtcRuntimeGateResources") {
    dependsOn(browserResources)
    from(browserResources.map { zipTree(it.archiveFile.get().asFile) })
    into(layout.buildDirectory.dir("runtime-conformance-assets"))
}
if (rtcBrowserGate) {
    check(kotlin.targets.findByName("wasmJs") != null) { "webrtcBrowserTests requires the wasmJs target" }
    kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
    kotlin.sourceSets.getByName("wasmJsTest").kotlin.srcDirs("src/runtimeConformanceTest/kotlin", "src/browserRuntimeTest/kotlin")
    kotlin.wasmJs { browser { testTask {
        dependsOn(rtcBrowserAssets)
        outputs.upToDateWhen { false }
        inputs.dir(project.file("karma.config.d"))
        environment("NATIVEKIT_WEBRTC_TEST_ASSETS", layout.buildDirectory.dir("runtime-conformance-assets").get().asFile.absolutePath)
        doFirst {
            val chrome = providers.environmentVariable("CHROME_BIN").orNull
                ?: error("webrtcBrowserTests requires CHROME_BIN pointing to installed Chrome/Chromium")
            check(project.file(chrome).isFile) { "CHROME_BIN does not point to an installed browser" }
            val driver = "nativekit/webrtc/nativekit-webrtc.mjs"
            val packaged = ZipFile(browserResources.get().archiveFile.get().asFile).use { jar ->
                val entry = jar.getEntry(driver) ?: error("WebRTC resources JAR omitted its real module")
                jar.getInputStream(entry).use { it.readBytes() }
            }
            val staged = layout.buildDirectory.file("runtime-conformance-assets/$driver").get().asFile
            check(staged.isFile && rtcSha(staged.readBytes()) == rtcSha(packaged)) { "Browser test module differs from the fresh resources JAR" }
            environment("NATIVEKIT_WEBRTC_TEST_RESOURCE_SHA256", rtcSha(packaged))
            project.delete(layout.buildDirectory.dir("test-results/wasmJsBrowserTest"))
        }
        useKarma { useChromeHeadless() }
    } } }
}
tasks.register("verifyWebRtcNativeRuntime") {
    group = "verification"
    if (rtcNativeGate) dependsOn("linuxX64Test")
    doLast { check(rtcNativeGate) { "Enable -PwebrtcNativeTests=true and supply the fresh runtime path/SHA" }; verifyRtcReport("linuxX64Test") }
}
tasks.register("verifyWebRtcBrowserRuntime") {
    group = "verification"
    if (rtcBrowserGate) dependsOn("wasmJsBrowserTest")
    doLast { check(rtcBrowserGate) { "Enable -PwebrtcBrowserTests=true and supply CHROME_BIN" }; verifyRtcReport("wasmJsBrowserTest") }
}
