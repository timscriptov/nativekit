import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.inject.Inject
import org.gradle.api.file.ArchiveOperations
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault

// SDK-source producer only. Published applications keep consuming the ordinary resources JAR.
// Central execution (after the root matrix terminates; tool paths must exist):
// nativekit-task ./gradlew --offline -PdevTarget=wasmJs \
//   -Pnativekit.cargo=/home/desktop/.cargo/bin/cargo -Pnativekit.rustc=/home/desktop/.cargo/bin/rustc \
//   -Pnativekit.wasmBindgen=/ABS/wasm-bindgen-0.2.130 \
//   -Pnativekit.rendererWasmCargoTargetDir=/ABS/reused-renderer-wasm-target :rhi:wasmResourcesJar
// build.json binds sources/recipes/modules/legal inputs and raw/final Wasm+bindgenJS hashes.
// Compatibility layout is intentionally unchanged; build.json identifies current source/binary
// provenance, not the historical alpha.1 archive. No runtime:fetch* task is used here.
@DisableCachingByDefault(because = "Cargo owns incremental state; source/tool/legal provenance is checked on every SDK resources build")
abstract class BuildRendererBrowserResources : DefaultTask() {
    @get:Internal abstract val rendererDirectory: DirectoryProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val rendererSources: ConfigurableFileCollection
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val modulesDirectory: DirectoryProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val rustNotices: DirectoryProperty
    @get:Internal abstract val registryNotices: DirectoryProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val registryNoticeSources: ConfigurableFileCollection
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val sdkLicense: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val recipe: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val moduleRecipe: RegularFileProperty
    @get:Input abstract val cargo: Property<String>
    @get:Input abstract val rustc: Property<String>
    @get:Input abstract val offline: Property<Boolean>
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val wasmBindgen: RegularFileProperty
    @get:LocalState abstract val cargoDirectory: DirectoryProperty
    @get:OutputDirectory abstract val directory: DirectoryProperty
    @get:Inject abstract val processes: ExecOperations
    @get:Inject abstract val archives: ArchiveOperations

    private val rustToolchain = "1.93.1"
    private val cargoCommit = "083ac5135"
    private val bindgenVersion = "0.2.130"
    private val resourcePath = "nativekit/renderer/0.1.0-alpha.1"
    private val maximumMemory = 536870912L
    private val maximumWasm = 8L * 1024 * 1024 // Same bound as the unchanged source wrapper.
    private val maximumTree = 64L * 1024 * 1024
    private val requiredFunctions = setOf("browserAbiVersion", "__wbg_webrenderer_free",
        "webrenderer_open", "webrenderer_backend", "webrenderer_adapterName",
        "webrenderer_hardwareAccelerated", "webrenderer_maxTextureSize", "webrenderer_resize",
        "webrenderer_upload", "webrenderer_removeImage", "webrenderer_render",
        "webrenderer_readPixels", "webrenderer_close")

    private fun sha(file: File): String = file.inputStream().buffered().use { input ->
        val digest = MessageDigest.getInstance("SHA-256"); val bytes = ByteArray(65536)
        while (true) { val count = input.read(bytes); if (count < 0) break; digest.update(bytes, 0, count) }
        digest.digest().joinToString("") { "%02x".format(it) }
    }
    private fun limited(destination: OutputStream, maximum: Long): OutputStream = object : FilterOutputStream(destination) {
        var written = 0L
        override fun write(value: Int) {
            check(written < maximum) { "Renderer build output exceeded its byte budget" }
            out.write(value); written++
        }
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            check(length >= 0 && written <= maximum - length) { "Renderer build output exceeded its byte budget" }
            out.write(bytes, offset, length); written += length
        }
    }
    private fun capture(arguments: List<String>, maximum: Long = 1024 * 1024): String {
        val bytes = ByteArrayOutputStream()
        processes.exec {
            commandLine(arguments); standardOutput = limited(bytes, maximum)
            environment("RUSTUP_AUTO_INSTALL","0")
            if (offline.get()) environment("CARGO_NET_OFFLINE","true")
        }
        return bytes.toString(Charsets.UTF_8).trim()
    }
    private fun move(from: File, to: File) {
        try { Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE) }
        catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(from.toPath(), to.toPath()) }
    }
    private fun safePath(value: String): String {
        check(value.isNotEmpty() && !File(value).isAbsolute && !value.contains('\\') &&
            value.split('/').none { it.isBlank() || it == "." || it == ".." }) { "Unsafe Renderer resource path" }
        return value
    }
    private fun files(root: File): List<File> {
        val base = root.canonicalFile.toPath()
        val result = mutableListOf<File>()
        var bytes = 0L
        for (file in root.walkTopDown().onEnter { dir ->
            check(!Files.isSymbolicLink(dir.toPath()) && dir.canonicalFile.toPath().startsWith(base)) { "Renderer resource directory is an escaping/cyclic link" }
            true
        }) {
            if (file.isFile) {
                check(!Files.isSymbolicLink(file.toPath()) && file.canonicalFile.toPath().startsWith(base)) { "Renderer resource escaped its source directory" }
                check(result.size < 4096) { "Renderer resources exceed the file-count budget" }
                safePath(file.relativeTo(root).invariantSeparatorsPath)
                check(file.length() <= maximumTree - bytes) { "Renderer resources exceed the total byte budget" }
                bytes += file.length(); result += file
            }
        }
        return result.sortedBy { it.relativeTo(root).invariantSeparatorsPath }
    }
    private fun copyRustNotices(destination: File, sysroot: File) {
        val source = rustNotices.get().asFile
        val actual = File(sysroot, "share/doc/rust")
        check(File(source, "COPYRIGHT-library.html").isFile && File(source, "licenses").isDirectory && File(source,"README.txt").isFile &&
            File(source, "README.txt").readText().contains("Rust $rustToolchain")) { "Full Rust $rustToolchain attribution inventory is required" }
        val legal = files(source).filter { it.name != "README.txt" }
        val expected = files(File(actual, "licenses")).map { "licenses/" + it.relativeTo(File(actual, "licenses")).invariantSeparatorsPath }.toSet() + "COPYRIGHT-library.html"
        check(legal.map { it.relativeTo(source).invariantSeparatorsPath }.toSet() == expected && expected.size > 1) {
            "Preserved Rust notices differ from the selected toolchain inventory; install Rust $rustToolchain rust-docs and retain its full legal payload"
        }
        for (file in files(source)) {
            val relative = file.relativeTo(source).invariantSeparatorsPath
            if (file.name != "README.txt") {
                val toolchainFile = File(actual, relative)
                check(toolchainFile.isFile && sha(file) == sha(toolchainFile)) { "Rust $rustToolchain notice bytes differ: $relative" }
            }
            file.copyTo(File(destination, relative).also { it.parentFile.mkdirs() })
        }
    }
    private fun lockEntries(lock: File): List<Map<String, String>> = lock.readText()
        .split(Regex("(?m)^\\[\\[package]]\\r?$" )).drop(1).map { block ->
            block.lineSequence().mapNotNull { line ->
                Regex("^([a-z_]+) = \"([^\"]*)\"$").matchEntire(line)?.destructured?.let { (key, value) -> key to value }
            }.toMap()
        }
    private fun notices(pkg: Map<*, *>, lock: List<Map<String, String>>, cargoHome: File, destination: File): Map<String, Any?> {
        val name = pkg["name"] as String; val version = pkg["version"] as String
        val source = pkg["source"] as? String
        check(source?.startsWith("registry+") == true) { "Renderer dependency must have a locked registry source: $name-$version" }
        val entry = lock.single { it["name"] == name && it["version"] == version && it["source"] == source }
        val checksum = entry["checksum"] ?: error("Missing registry checksum: $name-$version")
        check(checksum.matches(Regex("[0-9a-f]{64}"))) { "Invalid registry checksum: $name-$version" }
        val archive = File(cargoHome, "registry/cache").listFiles().orEmpty().filter(File::isDirectory)
            .map { File(it, "$name-$version.crate") }.filter(File::isFile)
            .firstOrNull { it.length() <= maximumTree && sha(it) == checksum }
            ?: error("Exact cached .crate archive needed for legal payload: $name-$version ($checksum); restore the locked registry archive, never synthesize an SPDX license")
        val hashes = sortedMapOf<String, String>()
        var bytes = 0L
        var primary = false
        // ArchiveOperations infers gzip from this owned name; no Project API is
        // accessed during task execution and no Python/tar executable is required.
        val tar = File(temporaryDir,"notice-archives/$name-$version.tar.gz").also { it.parentFile.mkdirs() }
        archive.copyTo(tar,overwrite=true)
        check(sha(tar) == checksum) { "Registry archive changed during notice staging: $name-$version" }
        val archivedManifest = File(temporaryDir,"notice-manifests/$name-$version.toml").also { it.parentFile.mkdirs() }
        archivedManifest.delete()
        val archivedVcs = File(temporaryDir,"notice-manifests/$name-$version.vcs.json")
        archivedVcs.delete()
        var manifestFound = false
        var expandedBytes = 0L; var entries = 0
        archives.tarTree(tar).visit {
            if (!isDirectory) {
                check(++entries <= 16384 && size >= 0 && size <= 256L*1024*1024-expandedBytes) { "Registry archive expanded payload exceeds budget: $name-$version" }
                expandedBytes += size
                if (relativePath.pathString == "$name-$version/Cargo.toml") {
                    check(!manifestFound && size in 1..1024L*1024) { "Missing/duplicate/oversize normalized registry manifest: $name-$version" }
                    copyTo(archivedManifest); manifestFound = true
                }
                if (relativePath.pathString == "$name-$version/.cargo_vcs_info.json") {
                    check(!archivedVcs.exists() && size in 1..65536) { "Invalid registry VCS identity: $name-$version" }
                    copyTo(archivedVcs)
                }
            }
        }
        check(manifestFound) { "Missing normalized manifest in locked archive: $name-$version" }
        val text = archivedManifest.readText()
        val packageSection = Regex("(?ms)^\\[package]\\r?\\n(.*?)(?=^\\[|\\z)").find(text)?.groupValues?.get(1)
            ?: error("Missing package table in locked archive: $name-$version")
        fun field(key: String): String? {
            val lines = packageSection.lineSequence().filter { it.startsWith("$key = ") }.toList()
            check(lines.size <= 1) { "Duplicate package metadata: $name-$version/$key" }
            val value = lines.singleOrNull()?.substringAfter(" = ") ?: return null
            return JsonSlurper().parseText(value) as? String ?: error("Unsupported normalized package metadata: $name-$version/$key")
        }
        check(field("name") == name && field("version") == version) { "Locked archive package identity mismatch: $name-$version" }
        val license = field("license")
        val licenseFile = field("license-file")?.let(::safePath)
        check(!license.isNullOrBlank() || licenseFile != null) { "Missing license declaration: $name-$version" }
        expandedBytes = 0L; entries = 0
        archives.tarTree(tar).visit {
            if (!isDirectory) {
                check(++entries <= 16384 && size >= 0 && size <= 256L*1024*1024-expandedBytes) { "Registry archive expanded payload exceeds budget: $name-$version" }
                expandedBytes += size
                val parts = relativePath.segments.toList()
                check(parts.size > 1 && parts[0] == "$name-$version") { "Unexpected registry archive root: $name-$version" }
                val relative = safePath(parts.drop(1).joinToString("/"))
                val leaf = parts.last().uppercase()
                if (leaf.startsWith("LICENSE") || leaf.startsWith("LICENCE") || leaf.startsWith("COPYING") ||
                    leaf.startsWith("NOTICE") || leaf.startsWith("PATENTS") || leaf.startsWith("COPYRIGHT") ||
                    leaf == "AUTHORS" || relative == licenseFile) {
                    check(size in 1..8L*1024*1024 && size <= maximumTree - bytes && hashes.size < 256) { "Dependency notices exceed byte/file budget: $name-$version" }
                    bytes += size
                    val output = File(destination, relative).also { it.parentFile.mkdirs() }
                    check(!output.exists()) { "Duplicate registry notice path: $name-$version/$relative" }
                    copyTo(output)
                    check(output.length() == size) { "Truncated registry notice: $name-$version/$relative" }
                    hashes[relative] = sha(output)
                    if (leaf.startsWith("LICENSE") || leaf.startsWith("LICENCE") || leaf.startsWith("COPYING") || relative == licenseFile) primary = true
                    if (leaf == "AUTHORS" && output.readText().contains("Permission is hereby granted") && output.readText().contains("Copyright", ignoreCase = true)) primary = true
                }
            }
        }
        if (!primary) {
            // Some published crates omit workspace-root licenses. Require exact upstream
            // bytes pinned to the VCS identity inside the checksum-verified crate.
            val supplied = File(registryNotices.get().asFile,"$name-$version")
            val provenance = File(supplied,"provenance.json")
            check(provenance.isFile && provenance.length() in 1..65536 && archivedVcs.isFile) {
                "Full locked license payload missing: $name-$version ($checksum); upstream evidence required before packaging"
            }
            val proof = JsonSlurper().parse(provenance) as Map<*,*>
            val vcs = JsonSlurper().parse(archivedVcs) as Map<*,*>
            val commit = (vcs["git"] as? Map<*,*>)?.get("sha1") as? String
            check(proof["crate"] == name && proof["version"] == version && proof["licenseExpression"] == license &&
                proof["registryChecksum"] == checksum && commit?.matches(Regex("[0-9a-f]{40}")) == true &&
                proof["vcsCommit"] == commit && (proof["upstreamUrl"] as? String)?.startsWith("https://") == true) {
                "Upstream license provenance differs from locked crate: $name-$version"
            }
            val suppliedFiles = proof["files"] as? Map<*,*> ?: error("Missing upstream license inventory: $name-$version")
            check(suppliedFiles.isNotEmpty() && suppliedFiles.size <= 256) { "Invalid upstream license inventory: $name-$version" }
            for ((path, expected) in suppliedFiles) {
                check(path is String && expected is String && expected.matches(Regex("[0-9a-f]{64}"))) { "Invalid upstream notice path/hash" }
                val relative = safePath(path)
                val file = File(supplied,relative)
                check(!Files.isSymbolicLink(file.toPath()) && file.canonicalFile.toPath().startsWith(supplied.canonicalFile.toPath()) &&
                    file.isFile && file.length() in 1..8L*1024*1024 && file.length() <= maximumTree-bytes && sha(file) == expected) {
                    "Upstream notice payload differs from provenance: $name-$version/$relative"
                }
                val output = File(destination,relative).also { it.parentFile.mkdirs() }
                check(!output.exists()) { "Duplicate upstream notice path: $name-$version/$relative" }
                file.copyTo(output); hashes[relative] = expected; bytes += file.length()
                val leaf = file.name.uppercase()
                if (leaf.startsWith("LICENSE") || leaf.startsWith("LICENCE") || leaf.startsWith("COPYING") || relative == licenseFile) primary = true
            }
            provenance.copyTo(File(destination,"provenance.json")); hashes["provenance.json"] = sha(provenance)
        }
        check(hashes.isNotEmpty() && primary) { "Full locked license payload missing: $name-$version ($checksum)" }
        return mapOf("name" to name, "version" to version, "license" to license, "licenseFile" to licenseFile, "registry" to source,
            "manifestSha256" to sha(archivedManifest), "registryChecksum" to checksum, "source" to "https://crates.io/api/v1/crates/$name/$version/download", "files" to hashes)
    }
    private fun wasmContract(file: File): Map<String, Any> {
        check(file.length() in 8..maximumWasm) { "Renderer Wasm exceeds the unchanged browser wrapper's 8MiB limit" }
        val data = file.readBytes()
        check(data.copyOfRange(0,8).contentEquals(byteArrayOf(0,97,115,109,1,0,0,0))) { "Invalid Renderer Wasm header" }
        var at = 8; var memory = false; var memoryExport = false; var exportSection = false
        val exports = sortedMapOf<String, Int>()
        fun number(end: Int): Int {
            var value = 0L; var shift = 0
            while (true) {
                check(at < end && shift < 35) { "Malformed Renderer Wasm integer" }
                val byte = data[at++].toInt() and 255
                value = value or ((byte and 127).toLong() shl shift)
                if ((byte and 128) == 0) break
                shift += 7
            }
            check(value <= Int.MAX_VALUE) { "Oversize Renderer Wasm integer" }
            return value.toInt()
        }
        while (at < data.size) {
            val section = data[at++].toInt() and 255
            val length = number(data.size)
            check(length <= data.size-at) { "Truncated Renderer Wasm section" }
            val end = at+length
            if (section == 5) {
                check(!memory && number(end) == 1 && number(end) == 1) { "Renderer requires one bounded non-shared 32-bit memory" }
                val minimum = number(end); val maximum = number(end)
                check(minimum <= maximum && maximum.toLong()*65536 <= maximumMemory && at == end) { "Renderer memory exceeds 512MiB" }
                memory = true
            } else if (section == 7) {
                check(!exportSection) { "Duplicate Renderer export section" }; exportSection = true
                val count = number(end); check(count <= 8192) { "Renderer export-count budget exceeded" }
                repeat(count) {
                    val size = number(end); check(size <= end-at) { "Truncated Renderer export" }
                    val name = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data,at,size)).toString(); at += size
                    check(at < end) { "Missing Renderer export kind" }
                    val kind = data[at++].toInt() and 255; number(end)
                    check(exports.put(name,kind) == null) { "Duplicate Renderer export" }
                    if (name == "memory" && kind == 2) memoryExport = true
                }
                check(at == end) { "Malformed Renderer exports" }
            }
            at = end
        }
        check(memory && memoryExport && exportSection && requiredFunctions.all { exports[it] == 0 }) {
            "Missing wasm-bindgen Renderer ABI exports (not the raw Text C ABI): ${requiredFunctions.filter { exports[it] != 0 }}"
        }
        return mapOf("abi" to 1, "requiredFunctions" to requiredFunctions.sorted(), "exports" to exports,
            "maximumMemoryBytes" to maximumMemory, "maximumModuleBytes" to maximumWasm)
    }
    private fun sourceHashes(): Map<String,String> {
        val hashes = sortedMapOf<String,String>()
        val rendererRoot = rendererDirectory.get().asFile.canonicalFile
        for (file in rendererSources.files.filter(File::isFile)) {
            val canonical = file.canonicalFile
            check(canonical.toPath().startsWith(rendererRoot.toPath())) { "Renderer source input escaped its directory" }
            hashes["renderer/"+canonical.relativeTo(rendererRoot).invariantSeparatorsPath] = sha(canonical)
        }
        val modules = modulesDirectory.get().asFile
        for (file in files(modules)) hashes["modules/"+file.relativeTo(modules).invariantSeparatorsPath] = sha(file)
        hashes["recipe/renderer-browser-resources.gradle.kts"] = sha(recipe.get().asFile)
        hashes["recipe/rhi-build.gradle.kts"] = sha(moduleRecipe.get().asFile)
        hashes["license/SDK"] = sha(sdkLicense.get().asFile)
        for (file in files(rustNotices.get().asFile)) hashes["license/rust/"+file.relativeTo(rustNotices.get().asFile).invariantSeparatorsPath] = sha(file)
        val registry = registryNotices.get().asFile
        for (file in registryNoticeSources.files.filter(File::isFile)) hashes["license/registry/"+file.relativeTo(registry).invariantSeparatorsPath] = sha(file)
        return hashes
    }
    @TaskAction fun build() {
        val initialSources = sourceHashes()
        val toolchain = "+$rustToolchain"
        val rustVersion = capture(listOf(rustc.get(),toolchain,"--version","--verbose"))
        check(rustVersion.lineSequence().first().startsWith("rustc $rustToolchain ")) { "Renderer requires Rust $rustToolchain" }
        val cargoVersion = capture(listOf(cargo.get(),toolchain,"--version","--verbose"))
        check(cargoVersion.lineSequence().first().startsWith("cargo ") && cargoVersion.contains("($cargoCommit ")) {
            "Renderer requires the Cargo component bundled with Rust $rustToolchain (commit $cargoCommit)"
        }
        val bindgen = wasmBindgen.get().asFile
        check(capture(listOf(bindgen.absolutePath,"--version")) == "wasm-bindgen $bindgenVersion") { "Renderer requires wasm-bindgen $bindgenVersion (matching Cargo.lock)" }
        val source = rendererDirectory.get().asFile
        val target = cargoDirectory.get().asFile.canonicalFile
        check(!target.toPath().startsWith(File(source,"src").canonicalFile.toPath())) { "Cargo target directory cannot overwrite Renderer sources" }
        val sysroot = File(capture(listOf(rustc.get(),toolchain,"--print","sysroot")))
        check(File(sysroot,"lib/rustlib/wasm32-unknown-unknown/lib").isDirectory) { "Install the Rust $rustToolchain wasm32-unknown-unknown target before building SDK Renderer resources" }
        val cargoHome = System.getenv("CARGO_HOME")?.let(::File) ?: File(System.getProperty("user.home"),".cargo")
        val manifest = File(source,"Cargo.toml"); val lockFile = File(source,"Cargo.lock")
        val lock = lockEntries(lockFile)
        check(lock.single { it["name"] == "wasm-bindgen" }["version"] == bindgenVersion) { "wasm-bindgen tool/lock version mismatch" }
        val offlineArgs = if (offline.get()) listOf("--offline") else emptyList()
        val command = listOf(cargo.get(),toolchain,"rustc","--locked","--manifest-path",manifest.absolutePath,
            "--lib","--crate-type=cdylib","--release","--target","wasm32-unknown-unknown","--jobs","1","--message-format=json-render-diagnostics") + offlineArgs +
            listOf("--","-C","strip=none","-C","link-arg=--max-memory=$maximumMemory")
        val log = File(temporaryDir,"cargo.jsonl").also { it.parentFile.mkdirs() }
        log.outputStream().use { output -> processes.exec {
            commandLine(command); workingDir(source); standardOutput = limited(output,64L*1024*1024)
            environment("CARGO_TARGET_DIR",target.absolutePath); environment("CARGO_BUILD_JOBS","1"); environment("CARGO_INCREMENTAL","0")
            environment("RUSTUP_TOOLCHAIN",rustToolchain); environment("RUSTC",rustc.get()); environment("RUSTUP_AUTO_INSTALL","0")
            if (offline.get()) environment("CARGO_NET_OFFLINE","true")
            environment.remove("RUSTFLAGS")
            environment("CARGO_ENCODED_RUSTFLAGS",listOf("--remap-path-prefix=${source.canonicalPath}=renderer",
                "--remap-path-prefix=${cargoHome.canonicalPath}=cargo","--remap-path-prefix=${target.absolutePath}=target").joinToString("\u001f"))
        } }
        val compiled = sortedSetOf<String>(); val features = mutableMapOf<String,Set<String>>(); val artifacts = mutableMapOf<String,Set<String>>(); var ownId: String? = null
        log.useLines { lines -> lines.filter(String::isNotBlank).forEach { line ->
            val message = JsonSlurper().parseText(line) as Map<*,*>
            if (message["reason"] == "compiler-artifact") {
                val id = message["package_id"] as String; compiled += id
                features[id] = features[id].orEmpty() + (message["features"] as List<*>).map { it as String }
                artifacts[id] = artifacts[id].orEmpty() + (message["filenames"] as List<*>).map { it as String }
                val targetInfo = message["target"] as Map<*,*>
                if (targetInfo["name"] == "nativekit_renderer" && File(targetInfo["src_path"] as String).canonicalFile == File(source,"src/lib.rs").canonicalFile) {
                    check(ownId == null || ownId == id) { "Ambiguous Renderer source package" }; ownId = id
                }
            }
        } }
        check(compiled.isNotEmpty()) { "Cargo reported no Renderer source artifacts" }
        val rootId = ownId ?: error("Cargo did not report the current Renderer source package")
        // Cargo's actual compiler messages include target and host proc-macro packages.
        // Do not run full-graph metadata: even --filter-platform can require unrelated
        // platform archives (for example Emscripten) during an offline SDK Wasm build.
        val packages = (compiled - rootId).map { id ->
            val match = Regex("^(registry\\+[^#]+)#([A-Za-z0-9_-]+)@([0-9][0-9A-Za-z.+-]*)$").matchEntire(id)
                ?: error("Unexpected/unlocked Renderer dependency source: $id")
            mapOf("id" to id, "source" to match.groupValues[1], "name" to match.groupValues[2], "version" to match.groupValues[3])
        }
        val raw = File(target,"wasm32-unknown-unknown/release/nativekit_renderer.wasm")
        check(artifacts[rootId].orEmpty().map { File(it).canonicalFile }.contains(raw.canonicalFile) && raw.length() in 8..128L*1024*1024) {
            "Cargo did not produce the current Renderer Wasm artifact; refusing any retained fallback"
        }
        // Bindgen and the provenance manifest consume one owned snapshot even when
        // the caller deliberately shares Cargo incremental state across invocations.
        val rawHash = sha(raw)
        val rawSnapshot = File(temporaryDir,"nativekit_renderer.wasm")
        raw.copyTo(rawSnapshot,overwrite=true)
        check(rawSnapshot.length() == raw.length() && sha(rawSnapshot) == rawHash && sha(raw) == rawHash) {
            "Renderer Cargo artifact changed while staging; use a separate rendererWasmCargoTargetDir for concurrent builds"
        }
        val staging = File(temporaryDir,"resources").apply { deleteRecursively(); mkdirs() }
        val component = File(staging,resourcePath).apply { mkdirs() }
        try {
            processes.exec { commandLine(bindgen.absolutePath,rawSnapshot.absolutePath,"--target","web","--out-dir",component.absolutePath,"--out-name","renderer") }
            val wasm = File(component,"renderer_bg.wasm"); val glue = File(component,"renderer.js")
            val contract = wasmContract(wasm)
            check(glue.length() in 1..2L*1024*1024) { "Generated Renderer JS exceeds its byte budget" }
            val js = glue.readText()
            check(Regex("export\\s+class\\s+WebRenderer\\b").containsMatchIn(js) &&
                Regex("export\\s+function\\s+browserAbiVersion\\s*\\(").containsMatchIn(js) &&
                Regex("export\\s*\\{[^}]*__wbg_init\\s+as\\s+default[^}]*}").containsMatchIn(js)) { "Generated JS lacks the wasm-bindgen Renderer ABI" }
            for (file in files(component)) check(file.length() <= 8L*1024*1024) { "Generated wasm-bindgen file exceeds byte limit" }
            val modules = modulesDirectory.get().asFile
            check(File(modules,"nativekit-renderer.mjs").isFile && File(modules,"nativekit-canvas2d.mjs").isFile) { "Missing current SDK Renderer wrappers" }
            for (file in files(modules)) {
                check(file.extension == "mjs" && file.length() <= 2L*1024*1024) { "Only bounded current source wrappers may overlay generated bindings" }
                val output = File(component,file.relativeTo(modules).invariantSeparatorsPath)
                check(!output.exists()) { "Source wrapper collides with generated Renderer bindings" }
                file.copyTo(output.also { it.parentFile.mkdirs() })
            }
            sdkLicense.get().asFile.copyTo(File(component,"LICENSE.txt"))
            lockFile.copyTo(File(component,"Cargo.lock"))
            copyRustNotices(File(component,"licenses/rust"),sysroot)
            val dependencies = packages.sortedBy { "${it["name"]}-${it["version"]}" }.map { pkg ->
                notices(pkg,lock,cargoHome,File(component,"licenses/crates/${pkg["name"]}-${pkg["version"]}")) +
                    mapOf("features" to features[pkg["id"] as String].orEmpty().sorted())
            }
            File(component,"licenses/dependencies.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf(
                "source" to "current-renderer-source", "rust" to rustToolchain, "wasm-bindgen" to bindgenVersion, "packages" to dependencies)))+"\n")
            File(component,"runtime.properties").writeText("schema=1\nrenderer.version=0.1.0-alpha.1\nsource=current-renderer-rust-source\nsourceBuilt=true\n"+
                "rust=$rustToolchain\nwgpu=${lock.single { it["name"] == "wgpu" }["version"]}\nwasm-bindgen=$bindgenVersion\nbrowser.abi=1\ntriple=wasm32-unknown-unknown\n"+
                "memory.maximum.bytes=$maximumMemory\nlibrary=$resourcePath/renderer_bg.wasm\nlibrary.sha256=${sha(wasm)}\n"+
                "renderer.js.sha256=${sha(glue)}\nrenderer_bg.wasm.sha256=${sha(wasm)}\nnativekit-renderer.mjs.sha256=${sha(File(component,"nativekit-renderer.mjs"))}\n")
            File(component,"SOURCE.txt").writeText("NativeKit Renderer: https://github.com/timscriptov/nativekit/tree/main/renderer\n"+
                "Built from the current SDK Rust sources and Cargo.lock, not the historical alpha.1 archive.\n"+
                "The versioned resource path is retained for existing wrapper imports; build.json binds actual source/recipe/tool/module/output hashes.\n"+
                "licenses/crates contains full notices from checksum-verified archives for compiled dependencies; licenses/rust retains the complete Rust $rustToolchain inventory.\n")
            val hashes = sourceHashes()
            check(hashes == initialSources) { "Renderer source/recipe/wrapper/notice inputs changed during compilation; rebuild from a stable SDK checkout" }
            val outputs = files(component).associate { it.relativeTo(component).invariantSeparatorsPath to sha(it) }.toSortedMap()
            File(component,"build.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf(
                "schema" to 1, "producer" to "current-renderer-rust-source", "target" to "wasm32-unknown-unknown", "profile" to "release",
                "resourcePath" to resourcePath, "abiContract" to contract, "rustc" to rustVersion, "cargo" to cargoVersion,
                "cargoExpectedCommit" to cargoCommit, "wasmBindgen" to "wasm-bindgen $bindgenVersion", "wasmBindgenSha256" to sha(bindgen),
                "offline" to offline.get(), "cargoLockSha256" to sha(lockFile), "rawWasmSha256" to rawHash,
                "wasmSha256" to sha(wasm), "bindgenJsSha256" to sha(glue), "sources" to hashes, "files" to outputs)))+"\n")
            files(component) // Verify final complete notice/module/manifest tree budget before publication.
            val output = directory.get().asFile
            val backup = File(temporaryDir,"previous").apply { deleteRecursively() }
            output.parentFile.mkdirs()
            if (output.exists()) move(output,backup)
            try { move(staging,output) } catch (error: Throwable) { if (backup.exists()) move(backup,output); throw error }
            backup.deleteRecursively()
        } finally { staging.deleteRecursively() }
    }
}

val buildRendererResources = tasks.register<BuildRendererBrowserResources>("buildRendererBrowserResources") {
    group = "build"; description = "Builds fresh wasm-bindgen Renderer resources and full locked notices from SDK Rust source"
    rendererDirectory.set(rootProject.layout.projectDirectory.dir("renderer"))
    rendererSources.from(rendererDirectory.map { it.asFileTree.matching { include("Cargo.toml","Cargo.lock","build.rs","build-wasm.sh","rust-toolchain","rust-toolchain.toml","src/**","include/**",".cargo/**") } })
    modulesDirectory.set(layout.projectDirectory.dir("src/wasmJsMain/resources/nativekit/renderer/0.1.0-alpha.1"))
    rustNotices.set(rootProject.layout.projectDirectory.dir("media/native/wasm-notices/rust"))
    registryNotices.set(layout.projectDirectory.dir("native/wasm-notices/registry"))
    registryNoticeSources.from(registryNotices.map { it.asFileTree })
    sdkLicense.set(rootProject.layout.projectDirectory.file("LICENSE"))
    recipe.set(layout.projectDirectory.file("renderer-browser-resources.gradle.kts"))
    moduleRecipe.set(layout.projectDirectory.file("build.gradle.kts"))
    cargo.set(providers.gradleProperty("nativekit.cargo").orElse("cargo"))
    rustc.set(providers.gradleProperty("nativekit.rustc").orElse("rustc"))
    val gradleOffline = gradle.startParameter.isOffline
    offline.set(providers.environmentVariable("CARGO_NET_OFFLINE").map { gradleOffline || it == "true" }.orElse(gradleOffline))
    wasmBindgen.set(layout.file(providers.provider {
        val name = providers.gradleProperty("nativekit.wasmBindgen").orElse(providers.environmentVariable("WASM_BINDGEN")).orElse("wasm-bindgen").get()
        val direct = File(name)
        if (direct.isAbsolute || name.contains('/') || name.contains('\\')) direct else
            System.getenv("PATH").orEmpty().split(File.pathSeparator).flatMap { listOf(File(it,name),File(it,"$name.exe")) }.firstOrNull(File::isFile)
                ?: error("wasm-bindgen 0.2.130 is required for SDK Renderer sources; set -Pnativekit.wasmBindgen=/path/to/wasm-bindgen")
    }))
    cargoDirectory.set(layout.dir(providers.gradleProperty("nativekit.rendererWasmCargoTargetDir").map { File(it) }
        .orElse(layout.buildDirectory.dir("cargo-renderer-wasm").map { it.asFile })))
    directory.set(layout.buildDirectory.dir("renderer-browser-resources"))
    outputs.upToDateWhen { false } // Recheck exact tools/legal source proof; Cargo reuses its separate target directory.
}
// Retain the old task/output directory name for SDK callers, with no pinned-archive input.
val unpackRendererResources = tasks.register<Sync>("unpackRendererWasmResources") {
    from(buildRendererResources.flatMap { it.directory })
    into(layout.buildDirectory.dir("wasm-resources"))
}
tasks.register<Jar>("wasmResourcesJar") {
    archiveClassifier.set("wasm-resources")
    isPreserveFileTimestamps = false; isReproducibleFileOrder = true
    from(unpackRendererResources)
}
