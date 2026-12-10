import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.inject.Inject
import org.gradle.process.ExecOperations
import org.gradle.work.DisableCachingByDefault

/** SDK source build only. Applications consume the resulting resources JAR. */
@DisableCachingByDefault(because = "Cargo owns its incremental cache and compiler/toolchain state")
abstract class BuildImageBrowserResources : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val modulesDirectory: DirectoryProperty
    @get:Internal abstract val nativeDirectory: DirectoryProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val nativeSources: ConfigurableFileCollection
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

    private fun sha(file: File): String = file.inputStream().buffered().use { input ->
        val digest=MessageDigest.getInstance("SHA-256");val bytes=ByteArray(65536)
        while(true){val count=input.read(bytes);if(count<0)break;digest.update(bytes,0,count)}
        digest.digest().joinToString(""){"%02x".format(it)}
    }
    private fun capture(arguments: List<String>): String {
        val output=ByteArrayOutputStream()
        processes.exec { commandLine(arguments);standardOutput=output }
        return output.toString(Charsets.UTF_8).trim()
    }
    private fun move(from: File,to: File) {
        try { Files.move(from.toPath(),to.toPath(),StandardCopyOption.ATOMIC_MOVE) }
        catch(_:java.nio.file.AtomicMoveNotSupportedException){Files.move(from.toPath(),to.toPath())}
    }
    @TaskAction fun build() {
        val toolchain="+${rustToolchain.get()}"
        val rustVersion=capture(listOf(rustc.get(),toolchain,"--version"))
        check(rustVersion.startsWith("rustc ${rustToolchain.get()} ")){"Image requires Rust ${rustToolchain.get()}"}
        val binaryenVersion=capture(listOf(wasmOpt.get().asFile.absolutePath,"--version"))
        check(binaryenVersion=="wasm-opt version 134"){"Image requires Binaryen 134.a"}
        val source=nativeDirectory.get().asFile
        val target=cargoDirectory.get().asFile
        val manifest=File(source,"Cargo.toml")
        val cargoHome=System.getenv("CARGO_HOME")?.let(::File)?:File(System.getProperty("user.home"),".cargo")
        val offlineArgs=if(offline.get())listOf("--offline")else emptyList()
        val log=File(temporaryDir,"cargo.jsonl").also{it.parentFile.mkdirs()}
        log.outputStream().use { output -> processes.exec {
            commandLine(listOf(cargo.get(),toolchain,"build","--locked","--manifest-path",manifest.absolutePath,
                "--lib","--release","--target","wasm32-unknown-unknown","--jobs","1","--message-format=json-render-diagnostics")+offlineArgs)
            workingDir(source);standardOutput=output
            environment("CARGO_TARGET_DIR",target.absolutePath);environment("CARGO_BUILD_JOBS","1");environment("CARGO_INCREMENTAL","0")
            environment.remove("RUSTFLAGS")
            environment("CARGO_ENCODED_RUSTFLAGS",listOf("-C","link-arg=--max-memory=1073741824",
                "--remap-path-prefix=${source.absolutePath}=nativekit-image",
                "--remap-path-prefix=${cargoHome.absolutePath}=cargo",
                "--remap-path-prefix=${target.absolutePath}=target").joinToString("\u001f"))
        } }
        val compiled=mutableSetOf<String>()
        log.useLines { lines -> lines.filter(String::isNotBlank).forEach { line ->
            val message=JsonSlurper().parseText(line) as Map<*,*>
            if(message["reason"]=="compiler-artifact")compiled+=message["package_id"] as String
        } }
        check(compiled.isNotEmpty()){"Cargo did not report Image artifacts"}
        val metadata=capture(listOf(cargo.get(),toolchain,"metadata","--locked","--format-version","1",
            "--manifest-path",manifest.absolutePath,"--filter-platform","wasm32-unknown-unknown")+offlineArgs)
        val packages=((JsonSlurper().parseText(metadata) as Map<*,*>)["packages"] as List<*>).map{it as Map<*,*>}
        check(packages.map{it["id"]}.containsAll(compiled)){"Missing Image dependency metadata"}
        val output=directory.get().asFile
        val staging=File(temporaryDir,"resources").apply{deleteRecursively();mkdirs()}
        val component=File(staging,"nativekit/image").apply{mkdirs()}
        try {
            val raw=File(target,"wasm32-unknown-unknown/release/nativekit_image.wasm")
            val wasm=File(component,"nativekit-image.wasm")
            processes.exec {
                commandLine(wasmOpt.get().asFile.absolutePath,raw.absolutePath,"-O2","--mvp-features",
                    "--enable-reference-types","--enable-multivalue","--enable-bulk-memory","--enable-sign-ext",
                    "--enable-mutable-globals","-o",wasm.absolutePath)
                environment("BINARYEN_CORES","1")
            }
            check(wasm.length() in 8..16L*1024*1024 && wasm.inputStream().use{it.readNBytes(8)}
                .contentEquals(byteArrayOf(0,97,115,109,1,0,0,0))){"Invalid Image Wasm module"}
            for(name in listOf("nativekit-image.mjs","nativekit-image-worker.mjs"))
                File(modulesDirectory.get().asFile,name).copyTo(File(component,name))
            sdkLicense.get().asFile.copyTo(File(component,"LICENSE.txt"))
            File(source,"Cargo.lock").copyTo(File(component,"Cargo.lock"))
            File(source,"wasm-exports.txt").copyTo(File(component,"exports.txt"))
            rustNotices.get().asFile.copyRecursively(File(component,"licenses/rust"))
            val notices=packages.filter{it["id"] in compiled && it["name"]!="nativekit-image"}
                .sortedBy{"${it["name"]}-${it["version"]}"}.map { pkg ->
                    val name=pkg["name"] as String;val version=pkg["version"] as String
                    val root=File(pkg["manifest_path"] as String).parentFile
                    check(pkg["source"]!=null){"Image dependency source must be in the locked registry: $name-$version"}
                    val licenses=root.walkTopDown().maxDepth(3).filter{it.isFile&&it.name.uppercase().let{
                        name->name.startsWith("LICENSE")||name.startsWith("COPYING")||name.startsWith("NOTICE")}}.toList()
                    check(licenses.isNotEmpty()&&!(pkg["license"] as? String).isNullOrBlank()){"Missing dependency license: $name-$version"}
                    for(license in licenses)license.copyTo(File(component,"licenses/crates/$name-$version/${license.relativeTo(root).invariantSeparatorsPath}")
                        .also{it.parentFile.mkdirs()})
                    mapOf("name" to name,"version" to version,"license" to pkg["license"],
                        "source" to "https://crates.io/api/v1/crates/$name/$version/download")
                }
            File(component,"licenses/dependencies.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(notices))+"\n")
            File(component,"SOURCE.txt").writeText("NativeKit Image: https://github.com/timscriptov/nativekit/tree/main/image/native\n"+
                "Cargo.lock pins dependency versions and registry checksums; licenses/dependencies.json lists sources.\n"+
                "licenses/rust preserves the Rust 1.93.1 standard-library attribution inventory.\n")
            val hashes=listOf("nativekit-image.wasm","nativekit-image.mjs","nativekit-image-worker.mjs","Cargo.lock","exports.txt")
                .associateWith{sha(File(component,it))}
            File(component,"build.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf(
                "abi" to 1,"rust" to rustVersion,"binaryen" to binaryenVersion,"binaryenSha256" to sha(wasmOpt.get().asFile),
                "maximumMemoryBytes" to 1073741824,"files" to hashes)))+"\n")
            val backup=File(temporaryDir,"previous").apply{deleteRecursively()}
            output.parentFile.mkdirs()
            if(output.exists())move(output,backup)
            try{move(staging,output)}catch(error:Throwable){if(backup.exists())move(backup,output);throw error}
            backup.deleteRecursively()
        } finally {staging.deleteRecursively()}
    }
}

val buildImageResources=tasks.register<BuildImageBrowserResources>("buildImageBrowserResources") {
    group="build";description="Builds fresh Image Wasm, worker modules and dependency notices from SDK sources"
    nativeDirectory.set(layout.projectDirectory.dir("native"))
    nativeSources.from(nativeDirectory.map{it.asFileTree.matching{include("Cargo.toml","Cargo.lock","src/**","wasm-exports.txt")}})
    modulesDirectory.set(layout.projectDirectory.dir("src/wasmJsMain/resources/nativekit/image"))
    rustNotices.set(rootProject.layout.projectDirectory.dir("media/native/wasm-notices/rust"))
    sdkLicense.set(rootProject.layout.projectDirectory.file("LICENSE"))
    cargo.set(providers.gradleProperty("nativekit.cargo").orElse("cargo"));rustc.set(providers.gradleProperty("nativekit.rustc").orElse("rustc"))
    rustToolchain.set("1.93.1");offline.set(gradle.startParameter.isOffline)
    wasmOpt.set(layout.file(providers.provider {
        val name=providers.gradleProperty("nativekit.wasmOpt").orElse(providers.environmentVariable("WASM_OPT")).orElse("wasm-opt").get()
        val direct=File(name)
        if(direct.isAbsolute||name.contains('/')||name.contains('\\'))direct else
            System.getenv("PATH").orEmpty().split(File.pathSeparator).flatMap{listOf(File(it,name),File(it,"$name.exe"))}
                .firstOrNull(File::isFile)?:error("Binaryen 134.a is required; set -Pnativekit.wasmOpt=/path/to/wasm-opt")
    }))
    cargoDirectory.set(layout.dir(providers.gradleProperty("nativekit.imageCargoTargetDir").map{File(it)}
        .orElse(layout.buildDirectory.dir("cargo-image-wasm").map{it.asFile})))
    directory.set(layout.buildDirectory.dir("browser-resources"))
}
tasks.register<Jar>("imageResourcesJar") {
    archiveClassifier.set("resources");isPreserveFileTimestamps=false;isReproducibleFileOrder=true
    from(buildImageResources.flatMap{it.directory})
}
