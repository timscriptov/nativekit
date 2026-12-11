@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.security.MessageDigest
import java.nio.file.Files
import java.util.zip.ZipFile
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.getByName("commonMain").dependencies { api(project(":text")); implementation(libs.coroutines) }
    sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val native = sourceSets.getByName("nativeMain")
        val posix = sourceSets.create("posixMain") { dependsOn(native) }
        targets.withType<KotlinNativeTarget>().configureEach {
            if (name != "mingwX64") compilations.getByName("main").defaultSourceSet.dependsOn(posix)
        }
    }
    if (providers.gradleProperty("wgpuTests").orNull == "true") {
        sourceSets.matching { it.name == "linuxX64Test" }.configureEach {
            kotlin.srcDir("src/gpuTest/kotlin")
            dependencies { implementation(libs.coroutines) }
        }
    }
    if (providers.gradleProperty("wgpuRuntimeTests").orNull == "true") {
        sourceSets.matching { it.name == "linuxX64Test" || it.name == "wasmJsTest" }.configureEach {
            kotlin.srcDir("src/runtimeConformanceTest/kotlin")
        }
        sourceSets.matching { it.name == "linuxX64Test" }.configureEach { kotlin.srcDir("src/nativeRuntimeTest/kotlin") }
        sourceSets.matching { it.name == "wasmJsTest" }.configureEach { kotlin.srcDir("src/browserRuntimeTest/kotlin") }
        if (targets.findByName("wasmJs") != null) wasmJs {
            browser { testTask { useKarma { useChromeHeadless() } } }
        }
    }
}

// SDK source artifacts compile the current Renderer; published clients consume this JAR.
apply(from = "renderer-browser-resources.gradle.kts")
publishing.publications.withType<MavenPublication>().matching { it.name == "kotlinMultiplatform" }.configureEach {
    artifact(tasks.named<Jar>("wasmResourcesJar"))
}

// Opt-in SDK gate: the same current-source resources JAR is validated and served to Chrome.
val rendererGateEnabled = providers.gradleProperty("wgpuRuntimeTests").orNull == "true"
val rendererGateJar = tasks.named<Jar>("wasmResourcesJar")
val rendererGateDirectory = layout.buildDirectory.dir("runtime-conformance-assets")
val rendererGatePath = "nativekit/renderer/0.1.0-alpha.1/"
val rendererGateStage = tasks.register<Sync>("stageRendererBrowserRuntimeResources") {
    dependsOn(rendererGateJar)
    from(rendererGateJar.map { zipTree(it.archiveFile.get().asFile) }) { include("${rendererGatePath}**") }
    into(rendererGateDirectory)
}
fun rendererGateSha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
fun rendererGateFileSha(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val block = ByteArray(65536)
        while (true) { val count = input.read(block); if (count < 0) break; digest.update(block, 0, count) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
fun rendererGateProof(): String {
    val producer = tasks.named("buildRendererBrowserResources").get().state
    check(producer.executed && !producer.skipped && producer.failure == null) { "Renderer browser gate requires the current source producer to execute" }
    val stagedRoot = rendererGateDirectory.get().dir(rendererGatePath).asFile
    val producedRoot = layout.buildDirectory.dir("renderer-browser-resources/$rendererGatePath").get().asFile
    val unpackedRoot = layout.buildDirectory.dir("wasm-resources/$rendererGatePath").get().asFile
    val hashes = sortedMapOf<String, String>()
    var total = 0L
    ZipFile(rendererGateJar.get().archiveFile.get().asFile).use { jar ->
        for (entry in jar.entries().asSequence().filter { !it.isDirectory && !it.name.startsWith("META-INF/") }) {
            check(entry.name.startsWith(rendererGatePath)) { "Unexpected Renderer JAR resource path" }
            val name = entry.name.removePrefix(rendererGatePath)
            check(name.isNotEmpty() && !name.contains('\\') && name.split('/').none { it.isBlank() || it == "." || it == ".." }) { "Unsafe Renderer JAR resource path" }
            check(hashes.size < 4096 && name !in hashes) { "Duplicate/oversized Renderer JAR inventory" }
            val maximum = if (name == "build.json") 1024 * 1024 else 8 * 1024 * 1024
            val bytes = jar.getInputStream(entry).use { it.readNBytes(maximum + 1) }
            check(bytes.isNotEmpty() && bytes.size <= maximum && bytes.size.toLong() <= 64L * 1024 * 1024 - total) { "Renderer JAR exceeds byte budget: $name" }
            total += bytes.size
            val hash = rendererGateSha(bytes)
            for (root in listOf(stagedRoot, producedRoot, unpackedRoot)) {
                val file = File(root, name)
                check(file.isFile && !Files.isSymbolicLink(file.toPath()) && file.length() == bytes.size.toLong() && rendererGateFileSha(file) == hash) {
                    "Renderer source producer/JAR/stage bytes differ: $name"
                }
            }
            hashes[name] = hash
        }
    }
    val required = setOf("renderer_bg.wasm", "renderer.js", "nativekit-renderer.mjs", "nativekit-canvas2d.mjs", "build.json", "Cargo.lock", "runtime.properties", "licenses/dependencies.json")
    check(hashes.keys.containsAll(required)) { "Renderer source JAR omitted required resources" }
    val metadata = JsonSlurper().parse(File(stagedRoot, "build.json")) as Map<*, *>
    val abi = metadata["abiContract"] as? Map<*, *> ?: error("Renderer source build omitted ABI provenance")
    check(metadata["schema"] == 1 && metadata["producer"] == "current-renderer-rust-source" && metadata["target"] == "wasm32-unknown-unknown" &&
        metadata["resourcePath"] == rendererGatePath.removeSuffix("/") && abi["abi"] == 1) { "Renderer resources are not the current source-built browser ABI" }
    check(metadata["files"] == hashes.filterKeys { it != "build.json" } && metadata["wasmSha256"] == hashes["renderer_bg.wasm"] &&
        metadata["bindgenJsSha256"] == hashes["renderer.js"]) { "Renderer producer output hash inventory mismatch" }
    val rendererRoot = rootProject.file("renderer")
    val expectedSources = fileTree(rendererRoot) { include("Cargo.toml", "Cargo.lock", "build.rs", "build-wasm.sh", "rust-toolchain", "rust-toolchain.toml", "src/**", "include/**", ".cargo/**") }
        .files.filter(File::isFile).associate { "renderer/" + it.relativeTo(rendererRoot).invariantSeparatorsPath to rendererGateFileSha(it) }.toMutableMap()
    val moduleRoot = project.file("src/wasmJsMain/resources/$rendererGatePath")
    fileTree(moduleRoot).files.filter(File::isFile).forEach { expectedSources["modules/" + it.relativeTo(moduleRoot).invariantSeparatorsPath] = rendererGateFileSha(it) }
    expectedSources["recipe/renderer-browser-resources.gradle.kts"] = rendererGateFileSha(project.file("renderer-browser-resources.gradle.kts"))
    expectedSources["recipe/rhi-build.gradle.kts"] = rendererGateFileSha(project.file("build.gradle.kts"))
    expectedSources["license/SDK"] = rendererGateFileSha(rootProject.file("LICENSE"))
    val rustRoot = rootProject.file("media/native/wasm-notices/rust")
    fileTree(rustRoot).files.filter(File::isFile).forEach { expectedSources["license/rust/" + it.relativeTo(rustRoot).invariantSeparatorsPath] = rendererGateFileSha(it) }
    val registryRoot = project.file("native/wasm-notices/registry")
    fileTree(registryRoot).files.filter(File::isFile).forEach { expectedSources["license/registry/" + it.relativeTo(registryRoot).invariantSeparatorsPath] = rendererGateFileSha(it) }
    check(metadata["sources"] == expectedSources && metadata["cargoLockSha256"] == expectedSources["renderer/Cargo.lock"]) { "Renderer provenance does not match this checkout's exact source/recipe/module/legal inputs" }
    for (root in listOf(stagedRoot, producedRoot, unpackedRoot)) {
        check(fileTree(root).files.filter(File::isFile).map { it.relativeTo(root).invariantSeparatorsPath }.toSet() == hashes.keys) { "Renderer producer/JAR/stage file inventory mismatch" }
    }
    val assets = hashes.filterKeys { it in required || it.endsWith(".js") || it.endsWith(".mjs") || it.endsWith(".wasm") }
    check(assets.size <= 64) { "Renderer executable asset inventory exceeds browser proof budget" }
    val functions = abi["requiredFunctions"] as? List<*> ?: error("Renderer omitted required Wasm functions")
    check(functions.containsAll(listOf("browserAbiVersion", "webrenderer_open", "webrenderer_readPixels", "webrenderer_close"))) { "Renderer source ABI provenance is incomplete" }
    return JsonOutput.toJson(mapOf("assets" to assets, "functions" to functions, "resourcePath" to rendererGatePath))
}
if (rendererGateEnabled && kotlin.targets.findByName("wasmJs") != null) {
    kotlin.wasmJs { browser { testTask {
        dependsOn(rendererGateStage)
        outputs.upToDateWhen { false }
        outputs.doNotCacheIf("Browser runtime conformance must execute in Chrome") { true }
        inputs.file(rendererGateJar.flatMap { it.archiveFile }).withPropertyName("rendererBrowserSourceJar").withPathSensitivity(PathSensitivity.NONE)
        inputs.dir(rendererGateDirectory).withPropertyName("rendererBrowserRuntime")
        inputs.dir(project.file("karma.config.d")).withPropertyName("rendererBrowserConfiguration")
        inputs.property("browserExecutable", providers.environmentVariable("CHROME_BIN").orElse("missing"))
        environment("NATIVEKIT_WGPU_TEST_ASSETS", rendererGateDirectory.get().dir(rendererGatePath).asFile.absolutePath)
        doFirst {
            val chrome = providers.environmentVariable("CHROME_BIN").orNull ?: error("Renderer browser gate requires CHROME_BIN")
            check(File(chrome).isAbsolute && File(chrome).isFile) { "CHROME_BIN must point to an installed browser" }
            environment("NATIVEKIT_WGPU_TEST_PROOF", rendererGateProof())
            project.delete(layout.buildDirectory.dir("test-results/wasmJsBrowserTest"))
        }
    } } }
}
tasks.register("verifyRendererBrowserRuntime") {
    group = "verification"
    description = "Requires current-source Renderer resources, served-byte proof, and all required browser runtime cases"
    if (rendererGateEnabled && kotlin.targets.findByName("wasmJs") != null) dependsOn("wasmJsBrowserTest")
    doLast {
        check(rendererGateEnabled && kotlin.targets.findByName("wasmJs") != null) { "Enable -PwgpuRuntimeTests=true and the wasmJs target; supply CHROME_BIN" }
        val state = tasks.named("wasmJsBrowserTest").get().state
        check(state.executed && !state.skipped && state.failure == null) { "Renderer browser gate requires a fresh executed test task" }
        val required = mapOf(
            "BrowserWgpuOwnerTest" to setOf("freshSourceAssets", "unavailableAdapterClassificationStaysUnknownAcrossTheBrowserBridge", "cancelledReadbackReleasesItsSlotWithoutClosingTheRenderer", "closeRejectsPendingSnapshotAndLeavesSiblingUsable", "realDeviceLossPreservesSiblingAndRecreatedDevice", "closeWhileRealMapIsPendingPreservesSibling", "cancelledCreationClosesTheLateContextAndReleasesItsCanvas"),
            "WgpuContextContractTest" to setOf("uploadsClipsMasksAndPixelOwnership", "snapshotsRetainDimensionsAcrossResizeAndSuspension", "failedFrameAndSiblingClosePreserveTheLiveOwner", "invalidInputAndCancelledCreationDoNotRequirePlatformAdapters"))
        val expected = required.flatMap { (owner, names) -> names.map { "$owner.$it" } }.toSet()
        val found = mutableSetOf<String>()
        val parser = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }.newDocumentBuilder()
        layout.buildDirectory.dir("test-results/wasmJsBrowserTest").get().asFile.listFiles { file -> file.extension == "xml" }?.forEach { file ->
            val cases = parser.parse(file).getElementsByTagName("testcase")
            for (index in 0 until cases.length) {
                val node = cases.item(index) as org.w3c.dom.Element
                val owner = required.keys.firstOrNull { node.getAttribute("classname").substringAfterLast('.') == it } ?: continue
                val name = required.getValue(owner).firstOrNull { node.getAttribute("name").startsWith(it) } ?: continue
                check(node.getElementsByTagName("failure").length == 0 && node.getElementsByTagName("error").length == 0 && node.getElementsByTagName("skipped").length == 0) { "Renderer browser conformance case failed or skipped" }
                found += "$owner.$name"
            }
        }
        check(found == expected) { "Renderer browser gate omitted required cases; stale, empty or filtered reports are not success: ${expected - found}" }
    }
}
