@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.jetbrains.kotlin.gradle.tasks.CInteropProcess
import org.gradle.api.publish.tasks.GenerateModuleMetadata
import groovy.json.JsonSlurper
import groovy.json.JsonOutput

plugins { alias(libs.plugins.kotlin.multiplatform) }
val usePrebuiltSdlInterop = providers.gradleProperty("usePrebuiltSdlInterop").orNull == "true"
val sdkKotlinCompilerVersion = libs.versions.kotlin.get()
val sdlPins = Properties().apply { rootProject.file("runtime/native-artifacts.properties").inputStream().use(::load) }
val unavailableDesktopPublications = mutableSetOf<String>()
val verifyDesktopPublications = tasks.register("verifyDesktopPublications") {
    group = "verification"
    description = "Checks that desktop host publications carry their transitive SDL ABI without classifier collisions"
    doFirst {
        check(unavailableDesktopPublications.isEmpty()) {
            "Desktop publication verification requires a supported host for: ${unavailableDesktopPublications.sorted().joinToString()}; these targets were not verified"
        }
    }
}
tasks.register("verifyLinuxPublications") { dependsOn(verifyDesktopPublications) }
// Browser host verification consumes only current SDK source producers and their JARs.
data class BrowserHostComponent(val module: String, val prefix: String, val task: String, val jar: String, val output: String)
val browserHostComponents = listOf(
    BrowserHostComponent("rhi", "nativekit/renderer/0.1.0-alpha.1/", "buildRendererBrowserResources", "wasmResourcesJar", "renderer-browser-resources"),
    BrowserHostComponent("text", "nativekit/text/", "buildTextBrowserResources", "wasmResourcesJar", "wasm-resources"),
    BrowserHostComponent("image", "nativekit/image/", "buildImageBrowserResources", "imageResourcesJar", "browser-resources"))
fun browserHostSha(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input -> val bytes = ByteArray(65536)
        while (true) { val count = input.read(bytes); if (count < 0) break; digest.update(bytes, 0, count) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
fun browserHostSourceInventory(spec: BrowserHostComponent): Map<String, String> {
    val owner = rootProject.project(":${spec.module}")
    val renderer = spec.module == "rhi"
    val source = if (renderer) rootProject.file("renderer") else owner.file("native")
    val patterns = if (renderer) arrayOf("Cargo.toml", "Cargo.lock", "build.rs", "build-wasm.sh", "rust-toolchain", "rust-toolchain.toml", "src/**", "include/**", ".cargo/**")
        else arrayOf("Cargo.toml", "Cargo.lock", "src/**", "include/**", "exports.txt", "wasm-exports.txt")
    val result = owner.fileTree(source) { include(*patterns) }.files.filter(File::isFile).associate {
        (if (renderer) "renderer/" else "native/") + it.relativeTo(source).invariantSeparatorsPath to browserHostSha(it)
    }.toMutableMap()
    fun inventory(root: File, prefix: String) {
        owner.fileTree(root).files.filter(File::isFile).forEach { result[prefix + it.relativeTo(root).invariantSeparatorsPath] = browserHostSha(it) }
    }
    inventory(owner.file("src/wasmJsMain/resources/${spec.prefix}"), "modules/")
    if (renderer) {
        result["recipe/renderer-browser-resources.gradle.kts"] = browserHostSha(owner.file("renderer-browser-resources.gradle.kts"))
        result["recipe/rhi-build.gradle.kts"] = browserHostSha(owner.file("build.gradle.kts"))
    } else {
        result["recipe/shared.gradle.kts"] = browserHostSha(rootProject.file("gradle/native-wasm-resources.gradle.kts"))
        result["recipe/module.gradle.kts"] = browserHostSha(owner.file(if (spec.module == "text") "build.gradle.kts" else "browser-resources.gradle.kts"))
    }
    result["license/SDK"] = browserHostSha(rootProject.file("LICENSE"))
    inventory(rootProject.file("media/native/wasm-notices/rust"), "license/rust/")
    inventory(owner.file("native/wasm-notices/registry"), "license/registry/")
    return result
}
fun browserHostJarInventory(jarFile: File, prefix: String, roots: List<File>): Map<String, String> {
    val hashes = sortedMapOf<String, String>(); var total = 0L
    ZipFile(jarFile).use { jar ->
        for (entry in jar.entries().asSequence().filter { !it.isDirectory && !it.name.startsWith("META-INF/") }) {
            check(entry.name.startsWith(prefix)) { "Unexpected browser host JAR resource path" }
            val name = entry.name.removePrefix(prefix)
            check(name.isNotEmpty() && !name.contains('\\') && name.split('/').none { it.isBlank() || it == "." || it == ".." }) { "Unsafe browser host resource path" }
            check(hashes.size < 4096 && name !in hashes) { "Duplicate/oversized browser host JAR inventory" }
            val maximum = if (name.endsWith(".ttf")) 32 * 1024 * 1024 else if (name == "build.json") 2 * 1024 * 1024 else 16 * 1024 * 1024
            val bytes = jar.getInputStream(entry).use { it.readNBytes(maximum + 1) }
            check(bytes.isNotEmpty() && bytes.size <= maximum && bytes.size.toLong() <= 128L * 1024 * 1024 - total) { "Browser host JAR exceeds byte budget: $name" }
            total += bytes.size
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            for (root in roots) {
                val file = File(root, name)
                check(file.isFile && !Files.isSymbolicLink(file.toPath()) && file.canonicalFile.toPath().startsWith(root.canonicalFile.toPath()) &&
                    file.length() == bytes.size.toLong() && browserHostSha(file) == hash) { "Browser host producer/JAR/stage bytes differ: $prefix$name" }
            }
            hashes[name] = hash
        }
    }
    for (root in roots) check(fileTree(root).files.filter(File::isFile).map { it.relativeTo(root).invariantSeparatorsPath }.toSet() == hashes.keys) {
        "Browser host producer/JAR/stage file inventory mismatch: $prefix"
    }
    return hashes
}
fun browserHostProof(staging: File): String {
    val components = browserHostComponents.map { spec ->
        val owner = rootProject.project(":${spec.module}")
        val execution = owner.tasks.named(spec.task).get().state
        check(execution.executed && !execution.skipped && execution.failure == null) { "Browser host gate requires current source producer ${spec.module}:${spec.task} to execute" }
        val jar = owner.tasks.named<Jar>(spec.jar).get().archiveFile.get().asFile
        val produced = owner.layout.buildDirectory.dir("${spec.output}/${spec.prefix}").get().asFile
        val staged = File(staging, spec.prefix)
        val roots = if (spec.module == "rhi") listOf(produced, owner.layout.buildDirectory.dir("wasm-resources/${spec.prefix}").get().asFile, staged) else listOf(produced, staged)
        val hashes = browserHostJarInventory(jar, spec.prefix, roots)
        val metadata = JsonSlurper().parse(File(staged, "build.json")) as Map<*, *>
        val source = browserHostSourceInventory(spec)
        check(metadata["target"] == "wasm32-unknown-unknown" && metadata["sources"] == source && metadata["files"] == hashes.filterKeys { it != "build.json" }) {
            "Browser host runtime does not match the current exact source/recipe/lock/modules/legal inputs: ${spec.module}"
        }
        val renderer = spec.module == "rhi"
        val wasm = if (renderer) "renderer_bg.wasm" else "nativekit-${spec.module}.wasm"
        val required = setOf(wasm, "build.json", "Cargo.lock", "LICENSE.txt", "licenses/dependencies.json") +
            if (renderer) setOf("renderer.js", "nativekit-renderer.mjs", "nativekit-canvas2d.mjs", "runtime.properties") else setOf("exports.txt", "nativekit-${spec.module}.mjs", if (spec.module == "text") "nativekit-text-engine.mjs" else "nativekit-image-worker.mjs")
        check(hashes.keys.containsAll(required)) { "Browser host resources omitted required files: ${spec.module}" }
        val functions: List<*>
        if (renderer) {
            val abi = metadata["abiContract"] as? Map<*, *> ?: error("Missing Renderer ABI provenance")
            check(metadata["schema"] == 1 && metadata["producer"] == "current-renderer-rust-source" && metadata["resourcePath"] == spec.prefix.removeSuffix("/") && abi["abi"] == 1 &&
                metadata["cargoLockSha256"] == source["renderer/Cargo.lock"] && metadata["wasmSha256"] == hashes[wasm] && metadata["bindgenJsSha256"] == hashes["renderer.js"]) { "Invalid Renderer source provenance" }
            functions = abi["requiredFunctions"] as? List<*> ?: error("Missing Renderer ABI functions")
            check(functions.containsAll(listOf("browserAbiVersion", "webrenderer_open", "webrenderer_readPixels", "webrenderer_close"))) { "Incomplete Renderer browser ABI" }
        } else {
            functions = owner.file("native/wasm-exports.txt").readLines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }
            check(metadata["abi"] == 1 && metadata["exports"] == functions && functions.isNotEmpty()) { "Invalid ${spec.module} Wasm ABI provenance" }
        }
        val assets = hashes.filterKeys { it in required || it.endsWith(".wasm") || it.endsWith(".mjs") || it.endsWith(".js") }
        check(assets.size <= 64) { "Browser host executable inventory exceeded its file budget" }
        mapOf("name" to spec.module, "prefix" to spec.prefix, "wasm" to wasm, "functions" to functions, "assets" to assets)
    }
    val text = rootProject.project(":text")
    val fonts = browserHostJarInventory(text.tasks.named<Jar>("fontResourcesJar").get().archiveFile.get().asFile, "fonts/",
        listOf(text.file("src/resources/fonts"), File(staging, "fonts")))
    val requiredFonts = setOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf")
    check(fonts.keys.filter { it.endsWith(".ttf") }.toSet() == requiredFonts) { "Browser host font inventory changed; update the explicit served proof" }
    return JsonOutput.toJson(mapOf("components" to components, "fonts" to fonts.filterKeys { it in requiredFonts }))
}
kotlin {
    targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().matching {
        it.name in setOf("linuxX64", "linuxArm64", "mingwX64", "macosArm64", "macosX64")
    }.configureEach {
        val targetName = name
        val definitionName = if (targetName == "mingwX64") "sdl2-windows" else "sdl2"
        fun pin(key: String) = requireNotNull(sdlPins.getProperty("sdlInterop.$targetName.$key", sdlPins.getProperty("sdlInterop.$key"))) {
            "Missing SDL CInterop pin for $targetName: $key"
        }
        val binding = compilations.getByName("main").cinterops.create("sdl2") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/$definitionName.def"))
            includeDirs(project.file("src/nativeInterop/include"))
        }
        if (usePrebuiltSdlInterop && !targetName.startsWith("macos")) {
            evaluationDependsOn(":runtime")
            val fetch = rootProject.project(":runtime").tasks.named("fetch${targetName.replaceFirstChar(Char::uppercaseChar)}SdlInterop")
            val archive = providers.provider { fetch.get().outputs.files.singleFile }
            tasks.named<CInteropProcess>(binding.interopProcessingTaskName) {
                // Retain KGP's typed CInterop artifact/publication model, with the same
                // official compiler output. Only its generation action is replaced.
                produceUnpackagedKlib.set(true)
                dependsOn(fetch)
                inputs.file(archive).withPropertyName("pinnedSdlInterop").withPathSensitivity(PathSensitivity.NONE)
                inputs.property("sdlInteropCompiler", sdkKotlinCompilerVersion)
                for (key in listOf("source", "compiler", "abi", "header.sha256", "definition.sha256", "sha256"))
                    inputs.property("sdlInterop.$key", pin(key))
                if (targetName == "mingwX64") inputs.property("sdlInterop.windowsHeader.sha256", pin("windowsHeader.sha256"))
                actions.clear()
                doLast {
                    fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    val header = project.file("src/nativeInterop/include/nativekit_sdl2.h").readBytes()
                    val definition = project.file("src/nativeInterop/cinterop/$definitionName.def").readBytes()
                    val windowsHeader = if (targetName == "mingwX64") project.file("src/nativeInterop/include/nativekit_sdl2_windows.h").readBytes() else null
                    check(sha(header) == pin("header.sha256") && sha(definition) == pin("definition.sha256") &&
                        (windowsHeader == null || sha(windowsHeader) == pin("windowsHeader.sha256"))) { "SDL ABI source changed; regenerate and pin its CInterop artifacts" }
                    check(sdkKotlinCompilerVersion == pin("compiler")) { "SDL CInterop compiler pin must match the SDK compiler" }
                    val file = archive.get()
                    check(file.length() <= 16 * 1024 * 1024 && sha(file.readBytes()) == pin("sha256")) { "SDL CInterop archive checksum mismatch" }
                    val bytes = ZipFile(file).use { zip ->
                        val properties = Properties().apply { zip.getInputStream(checkNotNull(zip.getEntry("interop.properties"))).use(::load) }
                        check(properties.getProperty("source") == pin("source"))
                        check(properties.getProperty("compiler") == sdkKotlinCompilerVersion && properties.getProperty("abi") == pin("abi"))
                        check(properties.getProperty("target") == targetName && properties.getProperty("package") == "com.mcal.platform.sdl")
                        val nativeTarget = when (targetName) {
                            "mingwX64" -> "mingw_x64"
                            "linuxArm64" -> "linux_arm64"
                            else -> "linux_x64"
                        }
                        check(properties.getProperty("native_target") == nativeTarget)
                        val actualHeader = zip.getInputStream(checkNotNull(zip.getEntry("include/nativekit_sdl2.h"))).use { it.readNBytes(1024 * 1024) }
                        check(actualHeader.contentEquals(header)) { "SDL CInterop header differs from the SDK source" }
                        if (windowsHeader != null) {
                            val actualWindowsHeader = zip.getInputStream(checkNotNull(zip.getEntry("include/nativekit_sdl2_windows.h"))).use { it.readNBytes(1024 * 1024) }
                            val actualDefinition = zip.getInputStream(checkNotNull(zip.getEntry("interop/$definitionName.def"))).use { it.readNBytes(64 * 1024) }
                            check(actualWindowsHeader.contentEquals(windowsHeader) && actualDefinition.contentEquals(definition)) { "Windows SDL CInterop source differs from the SDK" }
                            check(properties.getProperty("windows.header.sha256") == pin("windowsHeader.sha256") &&
                                properties.getProperty("definition.sha256") == pin("definition.sha256"))
                        }
                        val data = zip.getInputStream(checkNotNull(zip.getEntry("interop/platform-cinterop-sdl2.klib"))).use { it.readNBytes(8 * 1024 * 1024 + 1) }
                        check(data.size <= 8 * 1024 * 1024 && sha(data) == properties.getProperty("library.sha256"))
                        val manifest = ZipInputStream(ByteArrayInputStream(data)).use { stream ->
                            var found: Properties? = null
                            while (true) {
                                val entry = stream.nextEntry ?: break
                                if (entry.name == "default/manifest") {
                                    found = Properties().apply { load(ByteArrayInputStream(stream.readNBytes(64 * 1024))) }; break
                                }
                            }
                            checkNotNull(found) { "SDL CInterop KLIB manifest is missing" }
                        }
                        check(manifest.getProperty("compiler_version") == sdkKotlinCompilerVersion && manifest.getProperty("abi_version") == pin("abi"))
                        check(manifest.getProperty("native_targets") == nativeTarget && manifest.getProperty("interop") == "true")
                        check(manifest.getProperty("package") == "com.mcal.platform.sdl" && manifest.getProperty("unique_name") == "com.github.timscriptov.nativekit:platform-cinterop-sdl2")
                        data
                    }
                    val output = outputFileProvider.get()
                    output.parentFile.mkdirs()
                    val temporary = output.resolveSibling(output.name + ".pinned.tmp")
                    try {
                        temporary.deleteRecursively(); temporary.mkdirs()
                        var total = 0
                        ZipInputStream(ByteArrayInputStream(bytes)).use { stream ->
                            while (true) {
                                val entry = stream.nextEntry ?: break
                                if (entry.isDirectory) continue
                                val path = entry.name
                                check(path.startsWith("default/") && !path.contains('\\') &&
                                    path.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Invalid SDL KLIB path" }
                                val data = stream.readNBytes(8 * 1024 * 1024 + 1)
                                total += data.size
                                check(data.size <= 8 * 1024 * 1024 && total <= 32 * 1024 * 1024) { "SDL KLIB exceeds its byte budget" }
                                val destination = temporary.resolve(path)
                                check(!destination.exists()) { "Duplicate SDL KLIB entry" }
                                destination.parentFile.mkdirs(); destination.writeBytes(data)
                            }
                        }
                        // Consumers of CInteropProcess retain KGP's default directory contract.
                        // This directory is a derived task output, with dependent compilers waiting.
                        if (output.exists()) check(output.deleteRecursively()) { "Cannot replace SDL KLIB output" }
                        Files.move(temporary.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    } finally { temporary.deleteRecursively() }
                    logger.lifecycle("Using verified SDL CInterop for $targetName, Kotlin/Native $sdkKotlinCompilerVersion")
                }
            }
        }
        // JitPack rewrites files of a native variant to the same module filename,
        // losing CInterop classifiers. Give the ABI its own Maven identity, so a
        // normal transitive dependency carries it without consumer metadata rules.
        val capital = targetName.replaceFirstChar(Char::uppercaseChar)
        val abiModule = "platform-sdl2-${targetName.lowercase()}"
        val abiDependencies = configurations.create("${targetName}SdlInteropApi") {
            isCanBeConsumed = false
            isCanBeResolved = false
            dependencies.add(project.dependencies.create("${project.group}:$abiModule:${project.version}@klib"))
        }
        val interop = tasks.named<CInteropProcess>(binding.interopProcessingTaskName)
        val packaged = tasks.register<Zip>("package${capital}SdlInterop") {
            dependsOn(interop)
            from(providers.provider { interop.get().outputFileProvider.get() })
            archiveFileName.set("$abiModule-${project.version}.klib")
            destinationDirectory.set(layout.buildDirectory.dir("libs/sdl-interop"))
            isPreserveFileTimestamps = false
            isReproducibleFileOrder = true
        }
        project.extensions.configure<PublishingExtension> {
            publications.create<MavenPublication>("sdlInterop$capital") {
                artifactId = abiModule
                artifact(packaged) { extension = "klib" }
                pom.packaging = "klib"
            }
        }
        project.afterEvaluate {
            configurations.named("${targetName}ApiElements") {
                extendsFrom(abiDependencies)
            }
            val metadataName = "generateMetadataFileFor${capital}Publication"
            // KGP omits publications for native targets disabled on this host. Their absence
            // must not prevent compiling other targets; the publication verifier stays strict.
            if (metadataName !in tasks.names) {
                unavailableDesktopPublications += targetName
                return@afterEvaluate
            }
            val metadata = tasks.named<GenerateModuleMetadata>(metadataName)
            metadata.configure {
                inputs.property("nativeKitTransitiveSdlAbi", abiModule)
                doLast {
                    // Keep KGP's source component/artifacts intact. Its Maven classifier
                    // remains available, but GMM selects the separately named ABI module.
                    val file = outputFile.get().asFile
                    @Suppress("UNCHECKED_CAST")
                    val model = JsonSlurper().parse(file) as MutableMap<String, Any?>
                    @Suppress("UNCHECKED_CAST")
                    val variants = model["variants"] as List<MutableMap<String, Any?>>
                    val api = variants.single { it["name"] == "${targetName}ApiElements-published" }
                    @Suppress("UNCHECKED_CAST")
                    val files = api["files"] as List<Map<String, Any?>>
                    val selected = files.filterNot { (it["url"] as String).endsWith("-cinterop-sdl2.klib") }
                    check(files.size == 2 && selected.size == 1) { "Unexpected desktop CInterop publication model" }
                    api["files"] = selected
                    file.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(model)) + "\n")
                }
            }
            verifyDesktopPublications.configure {
                dependsOn(metadata, packaged, "generatePomFileForSdlInterop${capital}Publication")
                inputs.file(metadata.flatMap { it.outputFile })
                inputs.file(packaged.flatMap { it.archiveFile })
                doLast {
                    val model = JsonSlurper().parse(metadata.get().outputFile.get().asFile) as Map<*, *>
                    val variants = model["variants"] as List<*>
                    val api = variants.map { it as Map<*, *> }.single { it["name"] == "${targetName}ApiElements-published" }
                    val files = api["files"] as List<*>
                    check(files.size == 1) { "Desktop host variant must publish one KLIB, with a separate transitive ABI" }
                    val dependency = (api["dependencies"] as List<*>).map { it as Map<*, *> }.single { it["module"] == abiModule }
                    val selector = (dependency["thirdPartyCompatibility"] as Map<*, *>)["artifactSelector"] as Map<*, *>
                    check(selector["extension"] == "klib") { "SDL ABI dependency must select its KLIB" }
                    ZipFile(packaged.get().archiveFile.get().asFile).use { zip ->
                        val manifest = Properties().apply { zip.getInputStream(checkNotNull(zip.getEntry("default/manifest"))).use(::load) }
                        check(manifest.getProperty("package") == "com.mcal.platform.sdl" && manifest.getProperty("interop") == "true")
                        check(manifest.getProperty("native_targets") == when (targetName) {
                            "mingwX64" -> "mingw_x64"
                            "linuxArm64" -> "linux_arm64"
                            "linuxX64" -> "linux_x64"
                            "macosArm64" -> "macos_arm64"
                            "macosX64" -> "macos_x64"
                            else -> error("Unknown desktop target: $targetName")
                        })
                    }
                    logger.lifecycle("Verified desktop publication and transitive SDL ABI for $targetName")
                }
            }
        }
    }
    sourceSets.getByName("commonMain").dependencies {
        api(project(":ui-renderer"))
        api(project(":lifecycle"))
        api(project(":io"))
        api(project(":capture"))
        api(project(":audio"))
        api(project(":media"))
        api(project(":webview"))
        api(project(":savedstate"))
        api(project(":image-ui"))
        api(project(":storage"))
        api(libs.coroutines)
    }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test); implementation(libs.atomicfu) }
    val desktopTargets = targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>()
        .filter { it.name in setOf("linuxX64", "linuxArm64", "mingwX64", "macosArm64", "macosX64") }
    if (desktopTargets.isNotEmpty()) {
        val common = sourceSets.getByName("commonMain")
        val native = sourceSets.maybeCreate("nativeMain").apply { if (common !in dependsOn) dependsOn(common) }
        val desktop = sourceSets.maybeCreate("desktopMain").apply { dependsOn(native) }
        if (desktopTargets.any { it.name.startsWith("linux") }) {
            val linux = sourceSets.maybeCreate("linuxMain").apply { dependsOn(desktop) }
            // Both hosts share one public KLIB. GTK/WebKit code is resolved from the
            // optional helper only when selected; this CInterop carries structs only.
            val host = sourceSets.maybeCreate("linuxGtkMain").apply {
                dependsOn(linux)
            }
            desktopTargets.filter { it.name.startsWith("linux") }.forEach {
                val leaf = it.compilations.getByName("main").defaultSourceSet
                if (host !in leaf.dependsOn) leaf.dependsOn(host)
                it.compilations.getByName("main").cinterops.create("gtkHost") {
                    definitionFile.set(project.file("src/nativeInterop/cinterop/gtk-host.def"))
                    includeDirs(rootProject.file("webview/native/linux"))
                }
            }
        }
        desktopTargets.filter { it.name == "mingwX64" }.forEach { it.compilations.getByName("main").defaultSourceSet.dependsOn(desktop) }
        desktopTargets.filter { it.name.startsWith("macos") }.forEach {
            sourceSets.getByName("macosMain").dependsOn(desktop)
        }
    }
    if ((providers.gradleProperty("linuxHostTests").orNull == "true" || providers.gradleProperty("linuxGtkHostTests").orNull == "true") && targets.findByName("linuxX64") != null) {
        val gtkHostTests = providers.gradleProperty("linuxGtkHostTests").orNull == "true"
        val gtkTestBackend = providers.gradleProperty("linuxGtkHostTestBackend").orElse("x11").get()
        require(!gtkHostTests || gtkTestBackend in setOf("x11", "wayland")) { "linuxGtkHostTestBackend must be exactly x11 or wayland" }
        val waylandDisplay = providers.environmentVariable("WAYLAND_DISPLAY").orNull
        val xdgRuntimeDirectory = providers.environmentVariable("XDG_RUNTIME_DIR").orNull
        if (gtkHostTests && gtkTestBackend == "wayland") {
            val display = requireNotNull(waylandDisplay) { "Wayland GTK host tests require WAYLAND_DISPLAY from the owned compositor runner" }
            require(display.isNotBlank() && '\u0000' !in display) { "Invalid Wayland display" }
            val runtimeDirectory = requireNotNull(xdgRuntimeDirectory) { "Wayland GTK host tests require XDG_RUNTIME_DIR from the owned compositor runner" }
            require(runtimeDirectory.isNotBlank() && '\u0000' !in runtimeDirectory && File(runtimeDirectory).isAbsolute) {
                "Wayland GTK host tests require an explicit absolute XDG_RUNTIME_DIR from the owned compositor runner"
            }
            require(providers.environmentVariable("DISPLAY").orNull == null) { "Wayland GTK host tests require DISPLAY to be absent; X11 fallback is not accepted" }
        }
        if (providers.gradleProperty("linuxHostTests").orNull == "true")
            sourceSets.getByName("linuxX64Test").kotlin.srcDir("src/linuxHostTest/kotlin")
        if (gtkHostTests) sourceSets.getByName("linuxX64Test").kotlin.srcDir("src/linuxGtkHostTest/kotlin")
        val assets = layout.buildDirectory.dir("linux-test-assets")
        val runtimePath=providers.gradleProperty("linuxHostTestRuntime").orNull
        val runtimeSha=providers.gradleProperty("linuxHostTestRuntimeSha256").orNull
        require((runtimePath==null)==(runtimeSha==null)) { "Set both linuxHostTestRuntime and linuxHostTestRuntimeSha256 for a fresh Linux host runtime" }
        val freshRuntime=runtimePath?.let { path ->
            val file=File(path)
            require(file.isAbsolute && path.isNotBlank()) { "linuxHostTestRuntime must be an absolute path" }
            require(runtimeSha!!.matches(Regex("[0-9a-f]{64}"))) { "linuxHostTestRuntimeSha256 must be a lowercase SHA-256" }
            file.canonicalFile
        }
        require(!gtkHostTests || freshRuntime != null) { "GTK host tests require an explicit fresh linuxHostTestRuntime and linuxHostTestRuntimeSha256; published runtime fallback is not accepted" }
        val helperPath = providers.gradleProperty("linuxGtkHostTestHelper").orNull
        val helperSha = providers.gradleProperty("linuxGtkHostTestHelperSha256").orNull
        val freshHelper = if (gtkHostTests) {
            require(!helperPath.isNullOrBlank() && helperSha != null && helperSha.matches(Regex("[0-9a-f]{64}"))) {
                "Set linuxGtkHostTestHelper and linuxGtkHostTestHelperSha256 to the fresh GTK/WebKit helper and lowercase SHA-256"
            }
            File(helperPath).also { require(it.isAbsolute) { "linuxGtkHostTestHelper must be absolute" } }.canonicalFile
        } else null
        fun hostRuntimeSha(file: File): String {
            val digest=MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input -> val bytes=ByteArray(65536);while(true){val n=input.read(bytes);if(n<0)break;digest.update(bytes,0,n)} }
            return digest.digest().joinToString(""){"%02x".format(it)}
        }
        val prepareAssets = tasks.register<Sync>("prepareLinuxHostTestResources") {
            into(assets)
            if(freshRuntime!=null) {
                inputs.file(freshRuntime).withPropertyName("freshHostRuntime").withPathSensitivity(PathSensitivity.NONE)
                inputs.property("freshHostRuntimeSha256",runtimeSha!!)
                from(freshRuntime) { into("lib");rename { "libnativekit_runtime.so" } }
                doFirst {
                    check(freshRuntime.isFile && freshRuntime.length()>0) { "Fresh Linux host runtime is missing" }
                    check(hostRuntimeSha(freshRuntime)==runtimeSha) { "Fresh Linux host runtime SHA-256 mismatch" }
                }
                doLast {
                    val staged=assets.get().asFile.resolve("lib/libnativekit_runtime.so")
                    check(staged.isFile && hostRuntimeSha(staged)==runtimeSha) { "Staged Linux host runtime SHA-256 mismatch" }
                }
            } else {
                dependsOn(":runtime:fetchLinuxX64Runtime")
                from(providers.provider { rootProject.project(":runtime").tasks.getByName("fetchLinuxX64Runtime")
                    .outputs.files.files.map { rootProject.zipTree(it) } })
            }
            if (freshHelper != null) {
                inputs.file(freshHelper).withPropertyName("freshGtkHostHelper").withPathSensitivity(PathSensitivity.NONE)
                inputs.property("freshGtkHostHelperSha256", helperSha!!)
                from(freshHelper) { into("lib"); rename { "libnativekit_webview.so" } }
                doFirst {
                    check(freshHelper.isFile && freshHelper.length() > 0 && hostRuntimeSha(freshHelper) == helperSha) { "Fresh GTK helper is missing or its SHA-256 differs" }
                }
                doLast {
                    check(hostRuntimeSha(assets.get().asFile.resolve("lib/libnativekit_webview.so")) == helperSha) { "Staged GTK helper SHA-256 mismatch" }
                }
            }
            from(rootProject.layout.projectDirectory.dir("text/src/resources"))
        }
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
            dependsOn(prepareAssets)
            environment("NATIVEKIT_LINUX_TEST_ASSETS", assets.get().asFile.absolutePath)
            inputs.dir(assets).withPropertyName("linuxHostAssets")
            if (gtkHostTests && name == "linuxX64Test") {
                environment("NATIVEKIT_LINUX_GTK_TEST_ENABLED", "1")
                environment("NATIVEKIT_RUNTIME_LIBRARY", assets.get().asFile.resolve("lib/libnativekit_runtime.so").absolutePath)
                environment("NATIVEKIT_LINUX_GTK_TEST_BACKEND", gtkTestBackend)
                environment("GDK_BACKEND", gtkTestBackend)
                inputs.property("linuxGtkHostTestBackend", gtkTestBackend)
                if (gtkTestBackend == "wayland") {
                    environment("WAYLAND_DISPLAY", checkNotNull(waylandDisplay))
                    environment("XDG_RUNTIME_DIR", checkNotNull(xdgRuntimeDirectory))
                }
                outputs.upToDateWhen { false }
                doFirst {
                    // Validate both actual loader inputs again even if the Sync task was up to date.
                    check(hostRuntimeSha(checkNotNull(freshRuntime)) == runtimeSha &&
                        hostRuntimeSha(assets.get().asFile.resolve("lib/libnativekit_runtime.so")) == runtimeSha) { "GTK test Root source/stage identity changed" }
                    check(hostRuntimeSha(checkNotNull(freshHelper)) == helperSha &&
                        hostRuntimeSha(assets.get().asFile.resolve("lib/libnativekit_webview.so")) == helperSha) { "GTK test helper source/stage identity changed" }
                    project.delete(layout.buildDirectory.dir("test-results/linuxX64Test"))
                }
            }
        }
    }
    if (providers.gradleProperty("browserHostTests").orNull == "true" && targets.findByName("wasmJs") != null) {
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/browserHostTest/kotlin")
        evaluationDependsOn(":rhi")
        val rendererResources=rootProject.project(":rhi").tasks.named("wasmResourcesJar")
        evaluationDependsOn(":text")
        evaluationDependsOn(":image")
        val textResources=rootProject.project(":text").tasks.named("wasmResourcesJar")
        val fontResources=rootProject.project(":text").tasks.named<Jar>("fontResourcesJar")
        val imageResources=rootProject.project(":image").tasks.named("imageResourcesJar")
        for (spec in browserHostComponents) rootProject.project(":${spec.module}").tasks.named(spec.task).configure {
            outputs.upToDateWhen { false }
            outputs.doNotCacheIf("Browser host gate requires current source resources") { true }
        }
        val assets = layout.buildDirectory.dir("browser-test-assets")
        val prepareAssets = tasks.register<Sync>("prepareBrowserHostTestResources") {
            dependsOn(textResources, imageResources, rendererResources, fontResources)
            duplicatesStrategy = DuplicatesStrategy.FAIL
            into(assets)
            from(textResources.map { rootProject.zipTree(it.outputs.files.singleFile) }) { exclude("META-INF/**") }
            from(imageResources.map { rootProject.zipTree(it.outputs.files.singleFile) }) { exclude("META-INF/**") }
            from(rendererResources.map { rootProject.zipTree(it.outputs.files.singleFile) }) { exclude("META-INF/**") }
            from(fontResources.map { rootProject.zipTree(it.archiveFile.get().asFile) }) { exclude("META-INF/**") }
            if (providers.gradleProperty("mediaHostTests").orNull == "true") {
                evaluationDependsOn(":media")
                val media=rootProject.project(":media").tasks.named("mediaResourcesJar")
                dependsOn(media)
                from(media.map { rootProject.zipTree(it.outputs.files.singleFile) }) { exclude("META-INF/**") }
            }
        }
        wasmJs { browser { testTask {
            dependsOn(prepareAssets)
            outputs.upToDateWhen { false }
            outputs.doNotCacheIf("Browser host conformance must execute in Chrome") { true }
            inputs.files(rendererResources, textResources, imageResources, fontResources).withPropertyName("browserHostSourceJars").withPathSensitivity(PathSensitivity.NONE)
            inputs.dir(assets).withPropertyName("browserHostRuntimeResources")
            inputs.dir(project.file("karma.config.d")).withPropertyName("browserHostConfiguration")
            inputs.property("browserExecutable", providers.environmentVariable("CHROME_BIN").orElse("system"))
            environment("NATIVEKIT_HOST_TEST_ASSETS", assets.get().asFile.absolutePath)
            doFirst {
                val chrome = providers.environmentVariable("CHROME_BIN").orNull ?: error("Browser host gate requires CHROME_BIN")
                check(File(chrome).isAbsolute && File(chrome).isFile) { "CHROME_BIN must point to an installed browser" }
                environment("NATIVEKIT_HOST_TEST_PROOF", browserHostProof(assets.get().asFile))
                project.delete(layout.buildDirectory.dir("test-results/wasmJsBrowserTest"))
            }
            useKarma { useChromeHeadless() }
        } } }
    }
    if (providers.gradleProperty("mediaHostTests").orNull == "true") {
        if (targets.findByName("linuxX64") != null && providers.gradleProperty("linuxHostTests").orNull == "true")
            sourceSets.getByName("linuxX64Test").kotlin.srcDir("src/linuxMediaHostTest/kotlin")
        if (targets.findByName("wasmJs") != null && providers.gradleProperty("browserHostTests").orNull == "true")
            sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/browserMediaHostTest/kotlin")
    }
}

// A successful filtered/empty/cached suite is not a full SDK browser host gate.
val browserHostGateEnabled = providers.gradleProperty("browserHostTests").orNull == "true"
tasks.register("verifyBrowserHostRuntime") {
    group = "verification"
    description = "Requires fresh RHI/Text/Image/font resources, served-byte proof, and all 31 browser host cases"
    if (browserHostGateEnabled && kotlin.targets.findByName("wasmJs") != null) dependsOn("wasmJsBrowserTest")
    doLast {
        check(browserHostGateEnabled && kotlin.targets.findByName("wasmJs") != null) { "Enable -PbrowserHostTests=true and wasmJs; supply CHROME_BIN and current source producer tools" }
        val execution = tasks.named("wasmJsBrowserTest").get().state
        check(execution.executed && !execution.skipped && execution.failure == null) { "Browser host gate requires a fresh executed test task" }
        val required = mapOf(
            "BrowserAsyncImageWindowTest" to setOf("sdkHostInstallsOwnerRendersStraightAlphaAndJoinsImageWorkersOnClose", "unidentifiedManualLaunchFailsBeforeMountingSdkDom"),
            "BrowserAudioWindowTest" to setOf("windowJoinsInheritedAudioBeforeApplicationClosed"),
            "BrowserCanvasKernelTest" to setOf("pixelsMasksClipsReadbackAndClosedOwnersFollowTheSharedContract", "oneCanvasHasOneOwnerAndCanBeReopenedAfterClose"),
            "BrowserCaptureWindowTest" to setOf("windowSuppliesCapturePixelsAndWaitsForDeviceShutdown"),
            "BrowserClipboardTest" to setOf("fallbackCopiesTheRequestedTextAndPreservesEditingSelection", "fallbackDenialStillRestoresFocusAndRemovesItsTemporaryEditor", "asynchronousWriteReportsItsPermissionResult"),
            "BrowserEditorAccessibilityTest" to setOf("clippedBidiGeometryAndVisualCaretUseTheActualTextEngine", "nativeEditorCompositionReplacesWholeGraphemesAndKeepsUtf16Selection", "sdkDomAccessibilityRoutesActionsAndRetiresRemovedAndClosedNodes", "retiredAccessibilityNodesCannotTargetRecreatedSemanticKeys"),
            "BrowserInputTest" to setOf("mouseChordFocusAndControllerDisconnectReleaseTheirOwnState"),
            "BrowserServicesTest" to setOf("pickerAndDropDeliverOwnedRandomAccessFiles", "closingWindowCancelsPendingPicker", "dropDeliveryIsBoundedAndFilesRemainOwnedByCollector"),
            "BrowserStartupTest" to setOf("startupReadyRemovesLoadingUi", "failureAfterStartupCreatesOneAccessibleRetryWithoutTechnicalDetails"),
            "BrowserWindowTest" to setOf(
                "noGpuStillRendersTextAcceptsInputAndResizes", "autoBackendPreservesStateAndWaitsForCanvasRecovery",
                "sdkOwnsRenderingPointerTextResizeAndShutdown", "removingTheMountDisposesJobsAndReleasesItsReservation",
                "createFailureClosesThePartialOwnerAndAllowsReopening", "cancellingFontStartupAbortsFetchesAndReleasesTheMount",
                "lostWebGlSurfaceReopensWithoutRecreatingApplicationState", "fullPageWindowFitsTheVisualViewportWhenTheKeyboardChangesIt",
                "failedApplicationShutdownIsReportedAndStillReleasesTheMount", "embeddedWindowsHaveIndependentInputFocus",
                "observedHostFrameFollowsPrepareDrawAndPresent"),
            "BrowserHostSourceAssetsTest" to setOf("freshSourceAssets"))
        val expected = required.flatMap { (owner, names) -> names.map { "$owner.$it" } }.toSet()
        check(expected.size == 31) { "Update the explicit browser host runtime ledger when changing its source set" }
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
                check(node.getElementsByTagName("failure").length == 0 && node.getElementsByTagName("error").length == 0 && node.getElementsByTagName("skipped").length == 0) { "Browser host runtime case failed or skipped; inspect its test report" }
                found += "$owner.$name"
            }
        }
        check(found == expected) { "Browser host runtime omitted required cases; stale, empty or filtered reports are not success: ${expected - found}" }
    }
}


// Explicit GTK selection has no SDL/published-runtime fallback. Missing prerequisites are failures.
val linuxGtkHostGateEnabled = providers.gradleProperty("linuxGtkHostTests").orNull == "true"
tasks.register("verifyLinuxGtkHostRuntime") {
    group = "verification"
    description = "Requires fresh Root/helper identities and actual public GTK/WebKit Kotlin host execution"
    if (linuxGtkHostGateEnabled && kotlin.targets.findByName("linuxX64") != null) dependsOn("linuxX64Test")
    doLast {
        check(linuxGtkHostGateEnabled && kotlin.targets.findByName("linuxX64") != null) { "Enable -PlinuxGtkHostTests=true and linuxX64 with the selected display backend and fresh Root/helper inputs" }
        val execution = tasks.named("linuxX64Test").get().state
        check(execution.executed && !execution.skipped && execution.failure == null) { "GTK host gate requires a fresh executed test task" }
        val required = setOf(
            "GtkTextInputTest.surroundingDeletionOffsetsDoNotSplitSurrogatePairs",
            "GtkWindowHostTest.publicGtkWindowRendersObservesFramesLoadsWebViewAndJoinsFinalizers")
        val found = mutableSetOf<String>()
        var total = 0
        val parser = DocumentBuilderFactory.newInstance().apply {
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }.newDocumentBuilder()
        layout.buildDirectory.dir("test-results/linuxX64Test").get().asFile.listFiles { file -> file.extension == "xml" }?.forEach { file ->
            val cases = parser.parse(file).getElementsByTagName("testcase")
            for (index in 0 until cases.length) {
                val node = cases.item(index) as Element
                total++
                check(node.getElementsByTagName("failure").length == 0 && node.getElementsByTagName("error").length == 0 && node.getElementsByTagName("skipped").length == 0) { "GTK host runtime test failed or skipped; inspect its current report" }
                val owner = node.getAttribute("classname").substringAfterLast('.')
                val name = node.getAttribute("name")
                for (test in required) if (test.substringBefore('.') == owner &&
                    (name == test.substringAfter('.') || name.startsWith(test.substringAfter('.') + "["))) found.add(test)
            }
        }
        check(total > 0 && found.containsAll(required)) { "GTK host gate omitted required current cases: ${required - found}" }
    }
}
