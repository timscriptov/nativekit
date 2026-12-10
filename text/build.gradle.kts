@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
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

// SDK-source verification only: never resolve a published text runtime as a gate input.
val textGateEnabled = providers.gradleProperty("textBrowserTests").orNull == "true"
val textGateJar = tasks.named<Jar>("wasmResourcesJar")
val textGateDirectory = layout.buildDirectory.dir("runtime-conformance-assets")
val textGateStage = tasks.register<Sync>("stageTextBrowserRuntimeResources") {
    dependsOn(textGateJar)
    from(textGateJar.map { zipTree(it.archiveFile.get().asFile) }) { include("nativekit/text/**") }
    into(textGateDirectory)
}
fun textGateSha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
fun textGateFileSha(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val block = ByteArray(65536)
        while (true) { val count = input.read(block); if (count < 0) break; digest.update(block, 0, count) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
fun textGateProof(): String {
    val names = mapOf("nativekit-text.wasm" to 8 * 1024 * 1024, "nativekit-text.mjs" to 1024 * 1024,
        "nativekit-text-engine.mjs" to 1024 * 1024, "build.json" to 1024 * 1024,
        "Cargo.lock" to 1024 * 1024, "exports.txt" to 65536)
    val hashes = ZipFile(textGateJar.get().archiveFile.get().asFile).use { jar ->
        names.mapValues { (name, maximum) ->
            val path = "nativekit/text/$name"
            check(jar.entries().asSequence().count { it.name == path } == 1) { "Fresh text resources JAR must contain exactly one $path" }
            val entry = checkNotNull(jar.getEntry(path))
            val bytes = jar.getInputStream(entry).use { it.readNBytes(maximum + 1) }
            check(bytes.isNotEmpty() && bytes.size <= maximum) { "Text browser gate asset exceeds its byte limit: $name" }
            val hash = textGateSha(bytes)
            val staged = textGateDirectory.get().file(path).asFile
            val produced = layout.buildDirectory.file("wasm-resources/$path").get().asFile
            check(staged.isFile && produced.isFile && staged.length() == bytes.size.toLong() && produced.length() == bytes.size.toLong() &&
                textGateFileSha(staged) == hash && textGateFileSha(produced) == hash) {
                "Browser text asset differs from the fresh source producer/JAR: $name"
            }
            hash
        }
    }
    val metadata = JsonSlurper().parse(textGateDirectory.get().file("nativekit/text/build.json").asFile) as Map<*, *>
    check(metadata["abi"] == 1 && metadata["target"] == "wasm32-unknown-unknown") { "Invalid fresh text build provenance" }
    val files = metadata["files"] as? Map<*, *> ?: error("Text build omitted file hashes")
    for ((name, hash) in hashes) if (name != "build.json") check(files[name] == hash) { "Text producer file hash mismatch: $name" }
    val sources = metadata["sources"] as? Map<*, *> ?: error("Text build omitted source hashes")
    val nativeInputs = fileTree("native") { include("Cargo.toml", "Cargo.lock", "src/**", "include/**", "exports.txt", "wasm-exports.txt") }
        .files.filter(File::isFile).associate { "native/" + it.relativeTo(project.file("native")).invariantSeparatorsPath to textGateFileSha(it) }
    check(sources.keys.filterIsInstance<String>().filter { it.startsWith("native/") }.toSet() == nativeInputs.keys) { "Text build native source inventory differs from this checkout" }
    val expectedSources = nativeInputs + mapOf(
        "recipe/shared.gradle.kts" to textGateFileSha(rootProject.file("gradle/native-wasm-resources.gradle.kts")),
        "recipe/module.gradle.kts" to textGateFileSha(project.file("build.gradle.kts")),
        "modules/nativekit-text.mjs" to textGateFileSha(project.file("src/wasmJsMain/resources/nativekit/text/nativekit-text.mjs")),
        "modules/nativekit-text-engine.mjs" to textGateFileSha(project.file("src/wasmJsMain/resources/nativekit/text/nativekit-text-engine.mjs")),
    )
    check(expectedSources.all { (name, hash) -> sources[name] == hash }) { "Text runtime was not built from this checkout's sources/recipes" }
    val exports = project.file("native/wasm-exports.txt").readLines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }
    check(metadata["exports"] == exports && "nk_text_layout_options" in exports && "nk_text_attachments" in exports) { "Text Wasm export provenance is incomplete" }
    val fonts = listOf("Inter.ttf", "NotoSansArabic.ttf").associateWith { name ->
        val file = project.file("src/resources/fonts/$name")
        check(file.isFile && file.length() in 1..32L * 1024 * 1024) { "Missing/oversized text test font: $name" }
        textGateFileSha(file)
    }
    return JsonOutput.toJson(mapOf("assets" to hashes, "fonts" to fonts, "exports" to exports))
}

val textGateKotlin = extensions.getByType<KotlinMultiplatformExtension>()
if (textGateEnabled) {
    check(textGateKotlin.targets.findByName("wasmJs") != null) { "textBrowserTests requires the wasmJs target" }
    textGateKotlin.sourceSets.getByName("wasmJsTest").kotlin.srcDirs("src/runtimeConformanceTest/kotlin", "src/wasmFontTest/kotlin")
    textGateKotlin.wasmJs { browser { testTask {
        dependsOn(textGateStage)
        outputs.upToDateWhen { false }
        inputs.file(textGateJar.flatMap { it.archiveFile }).withPropertyName("textBrowserSourceJar").withPathSensitivity(PathSensitivity.NONE)
        inputs.dir(textGateDirectory).withPropertyName("textBrowserRuntime")
        inputs.dir(project.file("karma.config.d")).withPropertyName("textBrowserTestConfiguration")
        inputs.dir(project.file("src/resources/fonts")).withPropertyName("textBrowserTestFonts")
        environment("NATIVEKIT_TEXT_TEST_ASSETS", textGateDirectory.get().dir("nativekit/text").asFile.absolutePath)
        environment("NATIVEKIT_FONT_DIRECTORY", project.file("src/resources/fonts").absolutePath)
        doFirst {
            val chrome = providers.environmentVariable("CHROME_BIN").orNull ?: error("textBrowserTests requires CHROME_BIN pointing to installed Chrome/Chromium")
            check(project.file(chrome).isFile) { "CHROME_BIN does not point to an installed browser" }
            environment("NATIVEKIT_TEXT_TEST_PROOF", textGateProof())
            project.delete(layout.buildDirectory.dir("test-results/wasmJsBrowserTest"))
        }
        useKarma { useChromeHeadless() }
    } } }
}
tasks.register("verifyTextBrowserRuntime") {
    group = "verification"
    description = "Requires fresh source-built text Wasm, served-asset proof, and every public browser runtime case"
    if (textGateEnabled) dependsOn("wasmJsBrowserTest")
    doLast {
        check(textGateEnabled) { "Enable -PtextBrowserTests=true and supply CHROME_BIN" }
        val state = tasks.named("wasmJsBrowserTest").get().state
        check(state.executed && !state.skipped && state.failure == null) { "Text browser gate requires a fresh executed test task" }
        val expected = setOf("freshSourceAssets", "ownership", "visualMovement", "attributedAttachments", "shaping", "creationFailure", "siblingEngines")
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
                if (!node.getAttribute("classname").contains("WasmTextRuntimeTest")) continue
                val name = expected.firstOrNull { node.getAttribute("name").startsWith(it) } ?: continue
                check(node.getElementsByTagName("failure").length == 0 && node.getElementsByTagName("error").length == 0 && node.getElementsByTagName("skipped").length == 0) { "Text browser conformance case failed or skipped" }
                found += name
            }
        }
        check(found == expected) { "Text browser gate omitted required cases; stale, empty or filtered reports are not success: ${expected - found}" }
    }
}

