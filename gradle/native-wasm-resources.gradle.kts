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
abstract class BuildNativeWasmResources : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val modulesDirectory: DirectoryProperty
    @get:Internal abstract val nativeDirectory: DirectoryProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val nativeSources: ConfigurableFileCollection
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) abstract val rustNotices: DirectoryProperty
    @get:Internal abstract val registryNotices: DirectoryProperty
    @get:InputFiles @get:PathSensitive(PathSensitivity.RELATIVE) abstract val registryNoticeSources: ConfigurableFileCollection
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val sdkLicense: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val sharedRecipe: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) abstract val moduleRecipe: RegularFileProperty
    @get:Input abstract val componentName: Property<String>
    @get:Input abstract val crateName: Property<String>
    @get:Input abstract val outputName: Property<String>
    @get:Input abstract val moduleNames: ListProperty<String>
    @get:Input abstract val maximumMemoryBytes: Property<Long>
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
    /** A few registry archives omit their upstream license files. Only an exact, pinned
     * upstream inventory may supply those files; never infer license text from an SPDX name. */
    private fun copyRegistryNotices(pkg: Map<*,*>, root: File, destination: File) {
        val name=pkg["name"] as String;val version=pkg["version"] as String
        val supplied=File(registryNotices.get().asFile,"$name-$version")
        val provenance=File(supplied,"provenance.json")
        check(provenance.isFile){"Missing dependency license: $name-$version"}
        val proof=JsonSlurper().parse(provenance) as Map<*,*>
        // Recent Cargo versions no longer leave .cargo-checksum.json in extracted crates.
        // Cargo --locked verified the archive; bind attribution to that same lock entry.
        val lockEntries=File(nativeDirectory.get().asFile,"Cargo.lock").readText()
            .split(Regex("(?m)^\\[\\[package]]\\r?$" )).drop(1).map { block ->
                block.lineSequence().mapNotNull { line ->
                    Regex("^([a-z_]+) = \"([^\"]*)\"$").matchEntire(line)?.destructured?.let { (key,value) -> key to value }
                }.toMap()
            }
        val locked=lockEntries.single { it["name"]==name && it["version"]==version && it["source"]==pkg["source"] }
        val checksum=locked["checksum"]
        val vcs=JsonSlurper().parse(File(root,".cargo_vcs_info.json")) as Map<*,*>
        val commit=(vcs["git"] as Map<*,*>)["sha1"]
        check(proof["crate"]==name && proof["version"]==version && proof["licenseExpression"]==pkg["license"] &&
            checksum is String && checksum.matches(Regex("[0-9a-f]{64}")) && proof["registryChecksum"]==checksum &&
            commit is String && commit.matches(Regex("[0-9a-f]{40}")) && proof["vcsCommit"]==commit) {
            "Dependency notice provenance differs from locked crate: $name-$version"
        }
        val upstream=proof["upstreamUrl"] as? String
        check(upstream?.startsWith("https://")==true){"Missing upstream notice location: $name-$version"}
        val files=proof["files"] as? Map<*,*> ?: error("Missing upstream notice hashes: $name-$version")
        check(files.isNotEmpty()) { "Empty upstream notice inventory: $name-$version" }
        val base=supplied.canonicalFile.toPath()
        for((relative,expected) in files) {
            check(relative is String && relative.isNotBlank() && !File(relative).isAbsolute &&
                relative.split('/','\\').none { it.isEmpty() || it=="." || it==".." } &&
                expected is String && expected.matches(Regex("[0-9a-f]{64}"))) { "Invalid upstream notice path/hash: $name-$version" }
            val source=File(supplied,relative)
            check(source.canonicalFile.toPath().startsWith(base) && source.isFile && sha(source)==expected) {
                "Upstream notice payload differs from provenance: $name-$version"
            }
            source.copyTo(File(destination,relative).also{it.parentFile.mkdirs()})
        }
        provenance.copyTo(File(destination,"provenance.json"))
    }
    private fun verifyWasm(file: File, expected: Set<String>) {
        val bytes=file.readBytes()
        var pos=8
        fun number(end:Int):Int {
            var value=0L;var shift=0
            while(true) {
                check(pos<end && shift<35){"Malformed Wasm integer"}
                val b=bytes[pos++].toInt() and 255
                value=value or ((b and 127).toLong() shl shift)
                if((b and 128)==0)break
                shift+=7
            }
            check(value<=Int.MAX_VALUE){"Oversize Wasm field"};return value.toInt()
        }
        var memoryVerified=false;var exportsVerified=false
        while(pos<bytes.size) {
            val id=bytes[pos++].toInt() and 255
            val length=number(bytes.size)
            check(length<=bytes.size-pos){"Truncated Wasm section"}
            val end=pos+length
            when(id) {
                5 -> {
                    check(number(end)==1){"Expected one defined Wasm memory"}
                    check(number(end)==1){"Wasm memory must have a 32-bit maximum"}
                    val min=number(end);val max=number(end)
                    check(min<=max && max.toLong()*65536<=maximumMemoryBytes.get()){"Wasm memory exceeds configured limit"}
                    check(pos==end);memoryVerified=true
                }
                7 -> {
                    val count=number(end);val actual=mutableSetOf<String>();var exportedMemory=false
                    repeat(count) {
                        val size=number(end);check(size<=end-pos){"Truncated Wasm export"}
                        val name=Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes,pos,size)).toString();pos+=size
                        check(pos<end);val kind=bytes[pos++].toInt() and 255;number(end)
                        if(name.startsWith("nk_${componentName.get()}_"))check(kind==0 && actual.add(name)){"Invalid Wasm export $name"}
                        if(name=="memory" && kind==2)exportedMemory=true
                    }
                    check(pos==end && actual==expected && exportedMemory){"Wasm exports differ from manifest: $actual"}
                    exportsVerified=true
                }
            }
            pos=end
        }
        check(memoryVerified && exportsVerified){"Wasm memory or exports section missing"}
    }
    @TaskAction fun build() {
        val toolchain="+${rustToolchain.get()}"
        val rustVersion=capture(listOf(rustc.get(),toolchain,"--version"))
        check(rustVersion.startsWith("rustc ${rustToolchain.get()} ")){"${componentName.get()} requires Rust ${rustToolchain.get()}"}
        val binaryenVersion=capture(listOf(wasmOpt.get().asFile.absolutePath,"--version"))
        check(binaryenVersion=="wasm-opt version 134"){"${componentName.get()} requires Binaryen 134.a"}
        val source=nativeDirectory.get().asFile
        val target=cargoDirectory.get().asFile
        val manifest=File(source,"Cargo.toml")
        val cargoHome=System.getenv("CARGO_HOME")?.let(::File)?:File(System.getProperty("user.home"),".cargo")
        val offlineArgs=if(offline.get())listOf("--offline")else emptyList()
        val log=File(temporaryDir,"cargo.jsonl").also{it.parentFile.mkdirs()}
        log.outputStream().use { output -> processes.exec {
            commandLine(listOf(cargo.get(),toolchain,"rustc","--locked","--manifest-path",manifest.absolutePath,
                "--lib","--crate-type=cdylib","--release","--target","wasm32-unknown-unknown","--jobs","1","--message-format=json-render-diagnostics")+offlineArgs)
            workingDir(source);standardOutput=output
            environment("CARGO_TARGET_DIR",target.absolutePath);environment("CARGO_BUILD_JOBS","1");environment("CARGO_INCREMENTAL","0")
            environment.remove("RUSTFLAGS")
            environment("CARGO_ENCODED_RUSTFLAGS",listOf("-C","link-arg=--max-memory=${maximumMemoryBytes.get()}",
                "--remap-path-prefix=${source.absolutePath}=${crateName.get()}",
                "--remap-path-prefix=${cargoHome.absolutePath}=cargo",
                "--remap-path-prefix=${target.absolutePath}=target").joinToString("\u001f"))
        } }
        val compiled=mutableSetOf<String>()
        log.useLines { lines -> lines.filter(String::isNotBlank).forEach { line ->
            val message=JsonSlurper().parseText(line) as Map<*,*>
            if(message["reason"]=="compiler-artifact")compiled+=message["package_id"] as String
        } }
        check(compiled.isNotEmpty()){"Cargo did not report ${componentName.get()} artifacts"}
        val metadata=capture(listOf(cargo.get(),toolchain,"metadata","--locked","--format-version","1",
            "--manifest-path",manifest.absolutePath,"--filter-platform","wasm32-unknown-unknown")+offlineArgs)
        val packages=((JsonSlurper().parseText(metadata) as Map<*,*>)["packages"] as List<*>).map{it as Map<*,*>}
        check(packages.map{it["id"]}.containsAll(compiled)){"Missing ${componentName.get()} dependency metadata"}
        val output=directory.get().asFile
        val staging=File(temporaryDir,"resources").apply{deleteRecursively();mkdirs()}
        val component=File(staging,"nativekit/${componentName.get()}").apply{mkdirs()}
        try {
            val raw=File(target,"wasm32-unknown-unknown/release/${crateName.get().replace('-', '_')}.wasm")
            val wasm=File(component,outputName.get())
            processes.exec {
                commandLine(wasmOpt.get().asFile.absolutePath,raw.absolutePath,"-O2","--mvp-features",
                    "--enable-reference-types","--enable-multivalue","--enable-bulk-memory","--enable-sign-ext",
                    "--enable-nontrapping-float-to-int",
                    "--enable-mutable-globals","-o",wasm.absolutePath)
                environment("BINARYEN_CORES","1")
            }
            check(wasm.length() in 8..16L*1024*1024 && wasm.inputStream().use{it.readNBytes(8)}
                .contentEquals(byteArrayOf(0,97,115,109,1,0,0,0))){"Invalid ${componentName.get()} Wasm module"}
            val exports=File(source,"wasm-exports.txt").readLines().map(String::trim).filter{it.isNotEmpty()&&!it.startsWith("#")}
            check(exports.isNotEmpty() && exports.distinct().size==exports.size){"Invalid Wasm export manifest"}
            verifyWasm(wasm,exports.toSet())
            for(name in moduleNames.get())
                File(modulesDirectory.get().asFile,name).copyTo(File(component,name))
            sdkLicense.get().asFile.copyTo(File(component,"LICENSE.txt"))
            File(source,"Cargo.lock").copyTo(File(component,"Cargo.lock"))
            File(source,"wasm-exports.txt").copyTo(File(component,"exports.txt"))
            rustNotices.get().asFile.copyRecursively(File(component,"licenses/rust"))
            val notices=packages.filter{it["id"] in compiled && it["name"]!=crateName.get()}
                .sortedBy{"${it["name"]}-${it["version"]}"}.map { pkg ->
                    val name=pkg["name"] as String;val version=pkg["version"] as String
                    val root=File(pkg["manifest_path"] as String).parentFile
                    check(pkg["source"]!=null){"Dependency source must be in the locked registry: $name-$version"}
                    val licenses=root.walkTopDown().maxDepth(3).filter{it.isFile&&it.name.uppercase().let{
                        name->name.startsWith("LICENSE")||name.startsWith("COPYING")||name.startsWith("NOTICE")}}.toList()
                    check(!(pkg["license"] as? String).isNullOrBlank()){"Missing dependency license expression: $name-$version"}
                    if(licenses.isEmpty())copyRegistryNotices(pkg,root,File(component,"licenses/crates/$name-$version").apply{mkdirs()})
                    for(license in licenses)license.copyTo(File(component,"licenses/crates/$name-$version/${license.relativeTo(root).invariantSeparatorsPath}")
                        .also{it.parentFile.mkdirs()})
                    mapOf("name" to name,"version" to version,"license" to pkg["license"],
                        "source" to "https://crates.io/api/v1/crates/$name/$version/download")
                }
            File(component,"licenses/dependencies.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(notices))+"\n")
            File(component,"SOURCE.txt").writeText("NativeKit ${componentName.get()}: https://github.com/timscriptov/nativekit/tree/main/${componentName.get()}/native\n"+
                "Cargo.lock pins dependency versions and registry checksums; licenses/dependencies.json lists sources.\n"+
                "licenses/rust preserves the Rust 1.93.1 standard-library attribution inventory.\n")
            val nativeRoot=source.canonicalFile
            val sources=nativeSources.files.filter(File::isFile).map(File::getCanonicalFile).sortedBy { it.path }.associate { canonical ->
                check(canonical.toPath().startsWith(nativeRoot.toPath())){"Native source escaped its module"}
                "native/"+canonical.relativeTo(nativeRoot).invariantSeparatorsPath to sha(canonical)
            }.toMutableMap()
            val moduleRoot=modulesDirectory.get().asFile.canonicalFile
            moduleRoot.walkTopDown().filter(File::isFile).forEach { file ->
                val canonical=file.canonicalFile
                check(canonical.toPath().startsWith(moduleRoot.toPath())){"Wasm module escaped its directory"}
                sources["modules/"+canonical.relativeTo(moduleRoot).invariantSeparatorsPath]=sha(canonical)
            }
            sources["recipe/shared.gradle.kts"]=sha(sharedRecipe.get().asFile)
            sources["recipe/module.gradle.kts"]=sha(moduleRecipe.get().asFile)
            sources["license/SDK"]=sha(sdkLicense.get().asFile)
            val noticesRoot=rustNotices.get().asFile
            noticesRoot.walkTopDown().filter(File::isFile).forEach { sources["license/rust/"+it.relativeTo(noticesRoot).invariantSeparatorsPath]=sha(it) }
            val registryRoot=registryNotices.get().asFile
            registryNoticeSources.files.filter(File::isFile).forEach {
                sources["license/registry/"+it.relativeTo(registryRoot).invariantSeparatorsPath]=sha(it)
            }
            val hashes=component.walkTopDown().filter(File::isFile).associate { it.relativeTo(component).invariantSeparatorsPath to sha(it) }.toSortedMap()
            File(component,"build.json").writeText(JsonOutput.prettyPrint(JsonOutput.toJson(mapOf(
                "abi" to 1,"rust" to rustVersion,"binaryen" to binaryenVersion,"binaryenSha256" to sha(wasmOpt.get().asFile),
                "target" to "wasm32-unknown-unknown","rawWasmSha256" to sha(raw),"exports" to exports,
                "maximumMemoryBytes" to maximumMemoryBytes.get(),"sources" to sources.toSortedMap(),"files" to hashes)))+"\n")
            val backup=File(temporaryDir,"previous").apply{deleteRecursively()}
            output.parentFile.mkdirs()
            if(output.exists())move(output,backup)
            try{move(staging,output)}catch(error:Throwable){if(backup.exists())move(backup,output);throw error}
            backup.deleteRecursively()
        } finally {staging.deleteRecursively()}
    }
}

@Suppress("UNCHECKED_CAST")
val nativeWasmSpec = extensions.extraProperties.get("nativekitWasmSpec") as Map<String, Any>
val wasmComponent = nativeWasmSpec.getValue("component") as String
tasks.register<BuildNativeWasmResources>(nativeWasmSpec.getValue("task") as String) {
    group="build";description="Builds fresh $wasmComponent Wasm, modules and dependency notices from SDK sources"
    nativeDirectory.set(layout.projectDirectory.dir("native"))
    nativeSources.from(nativeDirectory.map{it.asFileTree.matching{include("Cargo.toml","Cargo.lock","src/**","include/**","exports.txt","wasm-exports.txt")}})
    modulesDirectory.set(layout.projectDirectory.dir("src/wasmJsMain/resources/nativekit/$wasmComponent"))
    rustNotices.set(rootProject.layout.projectDirectory.dir("media/native/wasm-notices/rust"))
    registryNotices.set(layout.projectDirectory.dir("native/wasm-notices/registry"))
    registryNoticeSources.from(registryNotices.map{it.asFileTree})
    sdkLicense.set(rootProject.layout.projectDirectory.file("LICENSE"))
    sharedRecipe.set(rootProject.layout.projectDirectory.file("gradle/native-wasm-resources.gradle.kts"))
    moduleRecipe.set(layout.projectDirectory.file(nativeWasmSpec.getValue("recipe") as String))
    componentName.set(wasmComponent); crateName.set(nativeWasmSpec.getValue("crate") as String)
    outputName.set(nativeWasmSpec.getValue("output") as String)
    moduleNames.set(nativeWasmSpec.getValue("modules") as List<String>)
    maximumMemoryBytes.set(nativeWasmSpec.getValue("maxMemory") as Long)
    cargo.set(providers.gradleProperty("nativekit.cargo").orElse("cargo"));rustc.set(providers.gradleProperty("nativekit.rustc").orElse("rustc"))
    rustToolchain.set("1.93.1");offline.set(gradle.startParameter.isOffline)
    wasmOpt.set(layout.file(providers.provider {
        val name=providers.gradleProperty("nativekit.wasmOpt").orElse(providers.environmentVariable("WASM_OPT")).orElse("wasm-opt").get()
        val direct=File(name)
        if(direct.isAbsolute||name.contains('/')||name.contains('\\'))direct else
            System.getenv("PATH").orEmpty().split(File.pathSeparator).flatMap{listOf(File(it,name),File(it,"$name.exe"))}
                .firstOrNull(File::isFile)?:error("Binaryen 134.a is required; set -Pnativekit.wasmOpt=/path/to/wasm-opt")
    }))
    cargoDirectory.set(layout.dir(providers.gradleProperty(nativeWasmSpec.getValue("cargoProperty") as String).map{File(it)}
        .orElse(layout.buildDirectory.dir("cargo-$wasmComponent-wasm").map{it.asFile})))
    directory.set(layout.buildDirectory.dir(nativeWasmSpec.getValue("directory") as String))
}
