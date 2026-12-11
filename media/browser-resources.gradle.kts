import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.inject.Inject
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault

/** Source-build boundary only. Applications consume the resulting resources JAR. */
@DisableCachingByDefault(because = "Cargo maintains its own incremental cache and compiler/toolchain state")
abstract class BuildMediaBrowserResources : DefaultTask() {
    @get:Internal abstract val nativeDirectory: DirectoryProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val nativeSources: ConfigurableFileCollection
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val modulesDirectory: DirectoryProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val rustNotices: DirectoryProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val sdkLicense: RegularFileProperty
    @get:Input abstract val cargo: Property<String>
    @get:Input abstract val rustc: Property<String>
    @get:Input abstract val rustToolchain: Property<String>
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val wasmOpt: RegularFileProperty
    @get:Input abstract val offline: Property<Boolean>
    @get:LocalState abstract val cargoDirectory: DirectoryProperty
    @get:OutputDirectory abstract val directory: DirectoryProperty
    @get:Inject abstract val processes: ExecOperations

    private fun sha(file: File): String = file.inputStream().use { input ->
        val digest = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(65536)
        while (true) { val count=input.read(buffer); if (count<0) break; digest.update(buffer,0,count) }
        digest.digest().joinToString("") { "%02x".format(it) }
    }
    private fun capture(vararg arguments: String): String {
        val output=ByteArrayOutputStream()
        processes.exec { commandLine(*arguments); standardOutput=output }
        return output.toString(Charsets.UTF_8).trim()
    }
    private fun move(from: File, to: File) {
        try { Files.move(from.toPath(),to.toPath(),StandardCopyOption.ATOMIC_MOVE) }
        catch (_: java.nio.file.AtomicMoveNotSupportedException) { Files.move(from.toPath(),to.toPath()) }
    }
    @TaskAction fun build() {
        val rustVersion=capture(rustc.get(),"+${rustToolchain.get()}","--version")
        check(rustVersion.startsWith("rustc ${rustToolchain.get()} ")) { "Media requires Rust ${rustToolchain.get()}" }
        val binaryenVersion=capture(wasmOpt.get().asFile.absolutePath,"--version")
        check(binaryenVersion == "wasm-opt version 134") { "Media requires Binaryen 134.a (wasm-opt version 134)" }
        val source=nativeDirectory.get().asFile
        val target=cargoDirectory.get().asFile
        val manifest=File(source,"Cargo.toml")
        val cargoHome=System.getenv("CARGO_HOME")?.let(::File) ?: File(System.getProperty("user.home"),".cargo")
        val cargoLog=File(temporaryDir,"cargo.jsonl").also { it.parentFile.mkdirs() }
        val arguments=listOf(cargo.get(),"+${rustToolchain.get()}","rustc","--locked","--manifest-path",manifest.absolutePath,
            "--package","nativekit-media","--lib","--crate-type=cdylib","--release","--target","wasm32-unknown-unknown","--jobs","1","--message-format=json-render-diagnostics") +
            if (offline.get()) listOf("--offline") else emptyList()
        cargoLog.outputStream().use { log -> processes.exec {
            commandLine(arguments); workingDir(source); standardOutput=log
            environment("CARGO_TARGET_DIR",target.absolutePath); environment("CARGO_BUILD_JOBS","1"); environment("CARGO_INCREMENTAL","0")
            environment.remove("RUSTFLAGS")
            // Encoded flags preserve paths with spaces on every build host.
            environment("CARGO_ENCODED_RUSTFLAGS",listOf("-C","link-arg=--max-memory=134217728",
                "--remap-path-prefix=${source.absolutePath}=nativekit-media",
                "--remap-path-prefix=${cargoHome.absolutePath}=cargo",
                "--remap-path-prefix=${target.absolutePath}=target").joinToString("\u001f"))
        } }
        val compiled=mutableSetOf<String>()
        cargoLog.useLines { lines -> lines.filter(String::isNotBlank).forEach { line ->
            val message=JsonSlurper().parseText(line) as Map<*,*>
            if (message["reason"] == "compiler-artifact") compiled += message["package_id"] as String
        } }
        check(compiled.isNotEmpty()) { "Cargo did not report Media compilation artifacts" }
        val metadata=capture(*(listOf(cargo.get(),"+${rustToolchain.get()}","metadata","--locked","--format-version","1",
            "--manifest-path",manifest.absolutePath,"--filter-platform","wasm32-unknown-unknown") +
            if (offline.get()) listOf("--offline") else emptyList()).toTypedArray())
        val packages=((JsonSlurper().parseText(metadata) as Map<*,*>)["packages"] as List<*>).map { it as Map<*,*> }
        check(packages.map { it["id"] }.containsAll(compiled)) { "Missing Cargo package metadata" }
        val output=directory.get().asFile
        val staging=File(temporaryDir,"resources").apply { deleteRecursively(); mkdirs() }
        val component=File(staging,"nativekit/media").apply { mkdirs() }
        try {
            val raw=File(target,"wasm32-unknown-unknown/release/nativekit_media.wasm")
            val wasm=File(component,"nativekit-media.wasm")
            processes.exec { commandLine(wasmOpt.get().asFile.absolutePath,raw.absolutePath,"-O2","--asyncify",
                "--pass-arg=asyncify-imports@nativekit_media_host.read_at","--mvp-features","--enable-reference-types","--enable-multivalue",
                "--enable-bulk-memory","--enable-sign-ext","--enable-mutable-globals","-o",wasm.absolutePath)
                environment("BINARYEN_CORES","1") }
            check(wasm.length() in 8..8L*1024*1024 && wasm.inputStream().use { it.readNBytes(8) }
                .contentEquals(byteArrayOf(0,97,115,109,1,0,0,0))) { "Invalid Media Wasm module" }
            for (name in listOf("nativekit-media.mjs","nativekit-media-worker.mjs","nativekit-media-engine.mjs","nativekit-video-color.mjs")) {
                File(modulesDirectory.get().asFile,name).copyTo(File(component,name))
            }
            sdkLicense.get().asFile.copyTo(File(component,"LICENSE.txt"))
            File(source,"OPUS-PCM-LICENSE").copyTo(File(component,"licenses/OPUS-PCM-LICENSE"))
            File(source,"Cargo.lock").copyTo(File(component,"Cargo.lock"))
            rustNotices.get().asFile.copyRecursively(File(component,"licenses/rust"))
            val notices=packages.filter { it["id"] in compiled && it["name"] != "nativekit-media" }
                .sortedBy { "${it["name"]}-${it["version"]}" }.map { pkg ->
                    val name=pkg["name"] as String; val version=pkg["version"] as String
                    val root=File(pkg["manifest_path"] as String).parentFile
                    val destination=File(component,"licenses/crates/$name-$version").apply { mkdirs() }
                    val licenses=root.walkTopDown().maxDepth(3).filter { it.isFile &&
                        it.name.uppercase().let { name -> name.startsWith("LICENSE") || name.startsWith("COPYING") || name.startsWith("NOTICE") } }.toList()
                    check(licenses.isNotEmpty() && !(pkg["license"] as? String).isNullOrBlank()) { "Missing dependency license: $name-$version" }
                    for (license in licenses) license.copyTo(File(destination,license.relativeTo(root).path).also { it.parentFile.mkdirs() })
                    val local=pkg["source"] == null
                    if (local) {
                        check(root.canonicalFile.toPath().startsWith(source.canonicalFile.toPath())) { "Local dependency lies outside Media sources" }
                        root.walkTopDown().onEnter { it.name !in setOf("target",".git") }.filter(File::isFile).forEach { file ->
                            file.copyTo(File(component,"source/$name-$version/${file.relativeTo(root).invariantSeparatorsPath}").also { it.parentFile.mkdirs() })
                        }
                    }
                    mapOf("name" to name,"version" to version,"license" to pkg["license"],"source" to
                        if (local) "source/$name-$version" else "https://crates.io/api/v1/crates/$name/$version/download")
                }
            File(component,"licenses/dependencies.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(notices))+"\n")
            File(component,"SOURCE.txt").writeText("""
                NativeKit Media: https://github.com/timscriptov/nativekit/tree/main/media/native
                Cargo.lock identifies exact upstream crate versions and registry checksums.
                licenses/dependencies.json lists build/runtime dependencies and source download locations.
                Modified MPL-2.0 Symphonia crates, their source and licenses are included under source/.
                licenses/rust contains the Rust 1.93.1 standard-library attribution inventory.
                That upstream inventory includes platform-specific components not used by wasm32-unknown-unknown.
            """.trimIndent()+"\n")
            File(component,"build.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf(
                "rust" to rustVersion,"binaryen" to binaryenVersion,"binaryenSha256" to sha(wasmOpt.get().asFile),
                "cargoLockSha256" to sha(File(source,"Cargo.lock")),"rawWasmSha256" to sha(raw),"wasmSha256" to sha(wasm),
                "maximumMemoryBytes" to 134217728,"asyncifyImport" to "nativekit_media_host.read_at")))+"\n")
            val backup=File(temporaryDir,"previous").apply { deleteRecursively() }
            output.parentFile.mkdirs()
            if (output.exists()) move(output,backup)
            try { move(staging,output) } catch (error: Throwable) {
                if (backup.exists()) move(backup,output)
                throw error
            }
            backup.deleteRecursively()
        } finally { staging.deleteRecursively() }
    }
}

val buildMediaResources=tasks.register<BuildMediaBrowserResources>("buildMediaBrowserResources") {
    group="build"; description="Builds the bounded Asyncify Media decoder, workers and dependency notices from SDK sources"
    nativeDirectory.set(layout.projectDirectory.dir("native"))
    nativeSources.from(nativeDirectory.map { it.asFileTree.matching { exclude("target/**"); include("OPUS-PCM-LICENSE", "Cargo.toml","Cargo.lock","src/**","vendor/**") } })
    modulesDirectory.set(layout.projectDirectory.dir("src/wasmJsMain/resources/nativekit/media"))
    rustNotices.set(nativeDirectory.dir("wasm-notices/rust"))
    sdkLicense.set(rootProject.layout.projectDirectory.file("LICENSE"))
    cargo.set(providers.gradleProperty("nativekit.cargo").orElse("cargo")); rustc.set(providers.gradleProperty("nativekit.rustc").orElse("rustc"))
    rustToolchain.set("1.93.1"); offline.set(gradle.startParameter.isOffline)
    wasmOpt.set(layout.file(providers.provider {
        val name=providers.gradleProperty("nativekit.wasmOpt").orElse(providers.environmentVariable("WASM_OPT")).orElse("wasm-opt").get()
        val direct=File(name)
        if (direct.isAbsolute || name.contains('/') || name.contains('\\')) direct else
            System.getenv("PATH").orEmpty().split(File.pathSeparator).flatMap { path ->
                listOf(File(path,name),File(path,"$name.exe")) }.firstOrNull(File::isFile)
                ?: error("Binaryen 134.a is required for the SDK Media source build; set -Pnativekit.wasmOpt=/path/to/wasm-opt")
    }))
    cargoDirectory.set(layout.dir(providers.gradleProperty("nativekit.mediaCargoTargetDir")
        .map { File(it) }.orElse(layout.buildDirectory.dir("cargo-media-wasm").map { it.asFile })))
    directory.set(layout.buildDirectory.dir("browser-resources"))
}
tasks.register<Jar>("mediaResourcesJar") {
    archiveClassifier.set("resources"); isPreserveFileTimestamps=false; isReproducibleFileOrder=true
    from(buildMediaResources.flatMap { it.directory })
}
