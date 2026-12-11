import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import org.gradle.api.tasks.bundling.Zip

/** These source tasks never consume published runtime archives. */
object NativeRuntimeBuild {
    data class Target(val name:String,val triple:String,val kind:String,val arch:String) {
        val apple get()=kind=="ios" || kind=="macos"
        val android get()=kind=="android"
        val capital get()=name.replaceFirstChar(Char::uppercaseChar)
    }
    val targets=listOf(
        Target("linuxX64","x86_64-unknown-linux-gnu","linux","x86_64"),
        Target("linuxArm64","aarch64-unknown-linux-gnu","linux","aarch64"),
        Target("androidNativeArm64","aarch64-linux-android","android","aarch64"),
        Target("androidNativeX64","x86_64-linux-android","android","x86_64"),
        Target("mingwX64","x86_64-pc-windows-gnu","windows","x86_64"),
        Target("macosArm64","aarch64-apple-darwin","macos","arm64"),
        Target("macosX64","x86_64-apple-darwin","macos","x86_64"),
        Target("iosArm64","aarch64-apple-ios","ios","arm64"),
        Target("iosSimulatorArm64","aarch64-apple-ios-sim","ios","arm64"))
    val modules=listOf("runtime","renderer","text/native","qr/native","zip/native","net/native","audio/native","media/native","ui/native","webrtc/native","capture/native","image/native","storage/native")
    val manifests=listOf("text/native/exports.txt","ui/native/exports.txt","webrtc/native/exports.txt","capture/native/exports.txt","image/native/exports.txt","storage/native/exports.txt")
    fun hash(file:File):String { val digest=MessageDigest.getInstance("SHA-256");file.inputStream().buffered().use { input -> val b=ByteArray(65536);while(true){val n=input.read(b);if(n<0)break;digest.update(b,0,n)} };return digest.digest().joinToString(""){"%02x".format(it)} }
    fun sources(root:File):Map<String,String> {
        val result=sortedMapOf<String,String>()
        for(module in modules) {
            val base=File(root,module)
            base.walkTopDown().onEnter{it.name !in setOf("target","build",".git")}.filter{it.isFile}.forEach { file ->
                val relative=file.relativeTo(base).invariantSeparatorsPath
                if(relative=="Cargo.toml" || relative=="Cargo.lock" || relative=="build.rs" || relative=="exports.txt" || relative.startsWith("src/") || relative.startsWith("include/") || relative.startsWith("vendor/"))
                    result["$module/$relative"]=hash(file)
            }
        }
        result["runtime/native-build.gradle.kts"]=hash(File(root,"runtime/native-build.gradle.kts"))
        return result
    }
    fun command(project:org.gradle.api.Project, args:List<String>, env:Map<String,String> = emptyMap(), cwd:File=project.rootDir):String {
        val output=ByteArrayOutputStream()
        project.exec { commandLine(args);workingDir(cwd);environment(env);standardOutput=output }
        return output.toString(Charsets.UTF_8).trim()
    }
    @Suppress("UNCHECKED_CAST") fun json(file:File):Map<String,Any?> = JsonSlurper().parse(file) as Map<String,Any?>
    fun write(file:File, value:Any) {file.parentFile.mkdirs();file.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(value))+"\n")}
    fun fileNames(t:Target)=when(t.kind){"ios"->listOf("libnativekit_runtime.a");"macos"->listOf("libnativekit_runtime.a","libnativekit_runtime.dylib");"windows"->listOf("nativekit_runtime.dll");else->listOf("libnativekit_runtime.so")}
}

NativeRuntimeBuild.targets.forEach { target ->
    val root=rootProject.projectDir
    val output=layout.buildDirectory.dir("native-source/${target.name}")
    val cargoDirectory=layout.dir(providers.gradleProperty("nativekit.runtimeCargoTargetDir").map{File(it)}.orElse(layout.buildDirectory.dir("cargo-native-runtime").map{it.asFile}))
    val build=tasks.register("build${target.capital}Runtime") {
        group="native runtime";description="Build the combined ${target.name} runtime from current source"
        outputs.dir(output);outputs.upToDateWhen{false}
        doLast {
            val system=System.getProperty("os.name").lowercase()
            check(!target.apple || system.startsWith("mac")){"${target.name} requires a macOS/Xcode host"}
            val environment=mutableMapOf<String,String>("CARGO_TARGET_DIR" to cargoDirectory.get().asFile.absolutePath,"CARGO_BUILD_JOBS" to "1","CARGO_INCREMENTAL" to "0","RUSTFLAGS" to "","CARGO_ENCODED_RUSTFLAGS" to "")
            val prop="nativekit.runtime.${target.name}.linker"
            val configured=providers.gradleProperty(prop).orNull
            var ndk:File?=null
            if(target.android) {
                ndk=File(System.getenv("ANDROID_NDK_HOME") ?: error("ANDROID_NDK_HOME must name the installed Android NDK"))
                val host=when {system.startsWith("mac")->"darwin-x86_64";system.startsWith("linux")->"linux-x86_64";else->error("Android NDK host unsupported")}
                val bin=ndk.resolve("toolchains/llvm/prebuilt/$host/bin")
                val prefix=if(target.arch=="aarch64")"aarch64-linux-android" else "x86_64-linux-android"
                val linker=configured ?: bin.resolve("${prefix}26-clang").absolutePath
                check(File(linker).isFile){"Missing Android NDK linker: $linker"}
                environment["CARGO_TARGET_${target.triple.uppercase().replace('-','_')}_LINKER"]=linker
                environment["CC_${target.triple.replace('-','_')}"]=linker
                environment["CXX_${target.triple.replace('-','_')}"]=bin.resolve("${prefix}26-clang++").absolutePath
                environment["AR_${target.triple.replace('-','_')}"]=bin.resolve("llvm-ar").absolutePath
                environment["CARGO_ENCODED_RUSTFLAGS"]=listOf("-C","link-arg=-Wl,-z,max-page-size=16384","-C","link-arg=-Wl,-z,common-page-size=16384").joinToString("\u001f")
            } else if(target.apple) {
                val sdk=when(target.name){"iosArm64"->"iphoneos";"iosSimulatorArm64"->"iphonesimulator";else->"macosx"}
                environment["SDKROOT"]=NativeRuntimeBuild.command(project,listOf("xcrun","--sdk",sdk,"--show-sdk-path"))
                NativeRuntimeBuild.command(project,listOf("xcodebuild","-version"))
                environment[if(target.kind=="ios")"IPHONEOS_DEPLOYMENT_TARGET" else "MACOSX_DEPLOYMENT_TARGET"]=if(target.kind=="ios")"13.0" else "11.0"
            } else {
                val linker=configured ?: when(target.name){"linuxArm64"->"aarch64-linux-gnu-gcc";"mingwX64"->"x86_64-w64-mingw32-gcc";else->"cc"}
                NativeRuntimeBuild.command(project,listOf(linker,"--version"))
                environment["CARGO_TARGET_${target.triple.uppercase().replace('-','_')}_LINKER"]=linker
                environment["CC_${target.triple.replace('-','_')}"]=linker
            }
            val rustc=NativeRuntimeBuild.command(project,listOf("rustc","+1.93.1","--version"))
            check(rustc.startsWith("rustc 1.93.1 ")){"Rust 1.93.1 required"}
            val ndkVersion=ndk?.resolve("source.properties")?.also{check(it.isFile){"Missing NDK source.properties"}}?.readText()
            val sources=NativeRuntimeBuild.sources(root)
            val manifest=File(root,"runtime/Cargo.toml")
            val types=when(target.kind){"ios"->"staticlib";"macos"->"staticlib,cdylib";else->"cdylib"}
            val args=listOf("cargo","+1.93.1","rustc","--offline","--locked","--manifest-path",manifest.absolutePath,"--lib","--crate-type=$types","--target",target.triple,"--release","--jobs","1","--message-format=json")
            val log=NativeRuntimeBuild.command(project,args,environment,manifest.parentFile)
            check(sources==NativeRuntimeBuild.sources(root)){"Sources changed during runtime build"}
            val compiled=log.lineSequence().filter{it.isNotBlank()}.map{JsonSlurper().parseText(it) as Map<*,*>}.filter{it["reason"]=="compiler-artifact"}.map{it["package_id"] as String}.toSortedSet()
            check(compiled.isNotEmpty()){ "Cargo produced no artifact metadata" }
            val metadata=NativeRuntimeBuild.command(project,listOf("cargo","+1.93.1","metadata","--offline","--locked","--format-version","1","--manifest-path",manifest.absolutePath,"--filter-platform",target.triple),environment,manifest.parentFile)
            val dir=output.get().asFile.apply{deleteRecursively();mkdirs()}
            val built=cargoDirectory.get().asFile.resolve("${target.triple}/release")
            NativeRuntimeBuild.fileNames(target).forEach { name -> built.resolve(name).also{check(it.isFile){"Missing built $name"}}.copyTo(dir.resolve(name)) }
            if(target.kind=="macos") {
                val dylib=dir.resolve("libnativekit_runtime.dylib")
                NativeRuntimeBuild.command(project,listOf("install_name_tool","-id","@rpath/libnativekit_runtime.dylib",dylib.absolutePath))
                NativeRuntimeBuild.command(project,listOf("codesign","--force","--sign","-",dylib.absolutePath))
                NativeRuntimeBuild.command(project,listOf("codesign","--verify","--strict",dylib.absolutePath))
            }
            val hashes=NativeRuntimeBuild.fileNames(target).associateWith { name -> NativeRuntimeBuild.hash(dir.resolve(name)) }
            dir.resolve("cargo-metadata.json").writeText(metadata)
            NativeRuntimeBuild.write(dir.resolve("build.json"),mapOf("target" to target.name,"triple" to target.triple,"rustc" to rustc,"cargoArgs" to args.drop(2),"buildEnvironment" to environment.filterKeys{it!="CARGO_TARGET_DIR"},"sources" to sources,"files" to hashes,"compiled" to compiled,"ndk" to ndk?.canonicalPath,"ndkVersion" to ndkVersion))
        }
    }
    val validate=tasks.register("validate${target.capital}Runtime") {
        group="native runtime";description="Inspect the fresh ${target.name} runtime ABI and architecture"
        dependsOn(build);outputs.upToDateWhen{false}
        doLast {
            val dir=output.get().asFile
            val info=NativeRuntimeBuild.json(dir.resolve("build.json"))
            check(info["sources"]==NativeRuntimeBuild.sources(root)){"Runtime sources changed after build"}
            val hashes=info["files"] as Map<*,*>
            NativeRuntimeBuild.fileNames(target).forEach { check(hashes[it]==NativeRuntimeBuild.hash(dir.resolve(it))){"Runtime binary changed after build"} }
            val lookup=File(root,"runtime/src/lib.rs").readText().substringAfter("symbols!(").substringBefore("\n    )")
            val exports=NativeRuntimeBuild.manifests.flatMap { path -> File(root,path).readLines().map(String::trim).filter{it.isNotEmpty()&&!it.startsWith("#")} }
            check(exports.distinct().size==exports.size && exports.all{Regex("\\b"+Regex.escape(it)+"\\s*,").containsMatchIn(lookup)}){"Combined runtime lookup is missing a module manifest entry"}
            val binary=dir.resolve(if(target.kind=="windows")"nativekit_runtime.dll" else if(target.apple)"libnativekit_runtime.a" else "libnativekit_runtime.so")
            val nm=if(target.apple)listOf("xcrun","nm","-gU",binary.absolutePath) else listOf(providers.gradleProperty("nativekit.runtime.nm").orElse(if(target.kind=="windows")"x86_64-w64-mingw32-nm" else "nm").get(),"-g","--defined-only")+(if(target.kind=="windows")emptyList() else listOf("-D"))+listOf(binary.absolutePath)
            val symbols=NativeRuntimeBuild.command(project,nm)
            for(symbol in listOf("nk_runtime_lookup","nk_runtime_abi_version"))check(Regex("(?m)\\b_?"+symbol+"\\s*$").containsMatchIn(symbols)){"Runtime lacks $symbol"}
            val details=mutableMapOf<String,Any>("requiredLookupExports" to exports.sorted())
            if(target.apple) {
                val arch=NativeRuntimeBuild.command(project,listOf("xcrun","lipo","-archs",binary.absolutePath)).split(Regex("\\s+")).toSet()
                check(arch==setOf(target.arch)){"Wrong Apple runtime architecture: $arch"}
                if(target.kind=="macos") {
                    val dylib=dir.resolve("libnativekit_runtime.dylib")
                    val dynarch=NativeRuntimeBuild.command(project,listOf("xcrun","lipo","-archs",dylib.absolutePath)).split(Regex("\\s+")).toSet()
                    check(dynarch==setOf(target.arch)){"Wrong macOS dylib architecture"}
                    val dynamic=NativeRuntimeBuild.command(project,listOf("xcrun","nm","-gU",dylib.absolutePath))
                    for(symbol in listOf("nk_runtime_lookup","nk_runtime_abi_version"))check(Regex("(?m)\\b_?"+symbol+"\\s*$").containsMatchIn(dynamic)){"macOS dylib lacks $symbol"}
                    val id=NativeRuntimeBuild.command(project,listOf("otool","-D",dylib.absolutePath)).lineSequence().drop(1).map(String::trim).filter(String::isNotEmpty).toList()
                    check(id==listOf("@rpath/libnativekit_runtime.dylib")){"Invalid macOS runtime install name: $id"}
                    details["dylibDependencies"]=NativeRuntimeBuild.command(project,listOf("otool","-L",dylib.absolutePath))
                }
            } else if(target.kind=="windows") {
                val dump=NativeRuntimeBuild.command(project,listOf(providers.gradleProperty("nativekit.runtime.objdump").orElse("x86_64-w64-mingw32-objdump").get(),"-p",binary.absolutePath))
                check(dump.contains("pei-x86-64") || dump.contains("PE32+")){"Expected Windows x86_64 PE32+ DLL"}
                for(symbol in listOf("nk_runtime_lookup","nk_runtime_abi_version"))check(Regex("(?m)\\b"+symbol+"\\s*$").containsMatchIn(dump)){"Windows DLL does not export $symbol"}
                details["inspection"]=dump
            } else {
                val readelf=providers.gradleProperty("nativekit.runtime.readelf").orElse("readelf").get()
                val header=NativeRuntimeBuild.command(project,listOf(readelf,"-hW",binary.absolutePath))
                check(header.contains("ELF64") && header.contains(if(target.arch=="aarch64")"AArch64" else "X86-64",ignoreCase=true) && header.contains("DYN")){"ELF target architecture/type mismatch"}
                val program=NativeRuntimeBuild.command(project,listOf(readelf,"-lW",binary.absolutePath))
                val align=program.lineSequence().map(String::trim).filter{it.startsWith("LOAD ")}.map { line ->
                    val fields=line.split(Regex("\\s+"));val offset=fields[1].removePrefix("0x").toLong(16);val address=fields[2].removePrefix("0x").toLong(16)
                    val a=fields.last().removePrefix("0x").toLong(16);check(a>0 && offset%a==address%a){"Invalid ELF load segment congruence"};a
                }.toList()
                check(align.isNotEmpty() && align.all{it>0 && (it and (it-1))==0L} && (!target.android || align.all{it>=16384})){"Invalid PT_LOAD alignment: $align"}
                val dynamic=NativeRuntimeBuild.command(project,listOf(readelf,"-dW",binary.absolutePath))
                val needed=Regex("Shared library: \\[([^]]+)\\]").findAll(dynamic).map{it.groupValues[1]}.toList()
                details["loadAlignments"]=align;details["dependencies"]=needed
            }
            NativeRuntimeBuild.write(dir.resolve("validation.json"),details)
        }
    }
    val stage=tasks.register("stage${target.capital}Runtime") {
        group="native runtime";dependsOn(validate)
        val destination=layout.buildDirectory.dir("native-package/${target.name}")
        outputs.dir(destination);outputs.upToDateWhen{false}
        doLast {
            val built=output.get().asFile;val info=NativeRuntimeBuild.json(built.resolve("build.json"));val inspection=NativeRuntimeBuild.json(built.resolve("validation.json"))
            check(info["sources"]==NativeRuntimeBuild.sources(root)){"Runtime sources changed before packaging"}
            val binaries=info["files"] as Map<*,*>
            NativeRuntimeBuild.fileNames(target).forEach { check(binaries[it]==NativeRuntimeBuild.hash(built.resolve(it))){"Runtime binary changed after validation"} }
            val staged=destination.get().asFile.apply{deleteRecursively();mkdirs()}
            val lib=staged.resolve("lib").apply{mkdirs()}
            NativeRuntimeBuild.fileNames(target).forEach { built.resolve(it).copyTo(lib.resolve(it)) }
            val metadata=NativeRuntimeBuild.json(built.resolve("cargo-metadata.json"))
            val packages=metadata["packages"] as List<*>
            val compiled=(info["compiled"] as List<*>).toSet()
            check(packages.map{(it as Map<*,*>)["id"]}.containsAll(compiled)){"Missing compiled dependency metadata"}
            val notices=mutableListOf<Map<String,Any?>>()
            packages.map{it as Map<*,*>}.filter{it["id"] in compiled}.sortedBy{it["name"].toString()+it["version"].toString()}.forEach { pkg ->
                val name=pkg["name"] as String;val version=pkg["version"] as String
                val origin=File(pkg["manifest_path"] as String).parentFile
                val license=pkg["license"] as? String
                val found=origin.walkTopDown().maxDepth(3).filter{it.isFile && it.name.uppercase().let{n->n.startsWith("LICENSE")||n.startsWith("COPYING")||n.startsWith("NOTICE")}}.toList()
                val files=if(found.isEmpty() && pkg["source"]==null && name.startsWith("nativekit-") && license=="MIT")listOf(File(root,"LICENSE")) else found
                check(!license.isNullOrBlank() && files.isNotEmpty()){ "Missing license evidence for compiled dependency $name $version" }
                files.forEach { file -> val relative=if(file==File(root,"LICENSE"))"LICENSE" else file.relativeTo(origin).invariantSeparatorsPath;val dest=staged.resolve("licenses/crates/$name-$version/$relative");dest.parentFile.mkdirs();file.copyTo(dest,overwrite=true) }
                notices+=mapOf("name" to name,"version" to version,"license" to license,"source" to (pkg["source"] ?: "SDK source"))
            }
            if(target.android && (inspection["dependencies"] as List<*>).contains("libc++_shared.so")) {
                val ndk=File(info["ndk"] as? String ?: error("Missing Android NDK provenance"))
                val host=if(System.getProperty("os.name").startsWith("Mac",true))"darwin-x86_64" else "linux-x86_64"
                val arch=if(target.arch=="aarch64")"aarch64-linux-android" else "x86_64-linux-android"
                val cxx=ndk.resolve("toolchains/llvm/prebuilt/$host/sysroot/usr/lib/$arch/libc++_shared.so")
                check(cxx.isFile){"Missing matching NDK libc++_shared.so"}
                val readelf=providers.gradleProperty("nativekit.runtime.readelf").orElse("readelf").get()
                val header=NativeRuntimeBuild.command(project,listOf(readelf,"-hW",cxx.absolutePath))
                check(header.contains("ELF64") && header.contains(if(target.arch=="aarch64")"AArch64" else "X86-64",ignoreCase=true)){"NDK libc++ architecture mismatch"}
                val segments=NativeRuntimeBuild.command(project,listOf(readelf,"-lW",cxx.absolutePath)).lineSequence().map(String::trim).filter{it.startsWith("LOAD ")}.map{it.split(Regex("\\s+")).last().removePrefix("0x").toLong(16)}.toList()
                check(segments.isNotEmpty() && segments.all{it>=16384 && (it and (it-1))==0L}){"NDK libc++ is not 16 KiB aligned"}
                cxx.copyTo(lib.resolve("libc++_shared.so"))
                val notice=listOf("NOTICE","NOTICE.toolchain").map(ndk::resolve).firstOrNull(File::isFile) ?: error("Missing Android NDK notice")
                notice.copyTo(staged.resolve("licenses/NDK-NOTICE.txt"))
            }
            File(root,"LICENSE").copyTo(staged.resolve("LICENSE.txt"))
            File(root,"runtime/Cargo.lock").copyTo(staged.resolve("Cargo.lock"))
            NativeRuntimeBuild.modules.forEach { module ->
                val headers=File(root,"$module/include")
                if(headers.isDirectory)headers.copyRecursively(staged.resolve("licenses/headers/$module"))
            }
            NativeRuntimeBuild.manifests.forEach { path -> File(root,path).copyTo(staged.resolve("licenses/exports/$path").also{it.parentFile.mkdirs()}) }
            val rustNotices=File(root,"media/native/wasm-notices/rust")
            check(rustNotices.isDirectory && rustNotices.walkTopDown().any(File::isFile)){"Missing Rust standard library notices"}
            rustNotices.copyRecursively(staged.resolve("licenses/rust"))
            NativeRuntimeBuild.write(staged.resolve("licenses/dependencies.json"),notices)
            built.resolve("build.json").copyTo(staged.resolve("licenses/build.json"))
            built.resolve("validation.json").copyTo(staged.resolve("licenses/validation.json"))
            staged.resolve("runtime.properties").writeText("target=${target.name}\nabi=1\nsource=current-locked\n")
            val files=staged.walkTopDown().filter(File::isFile).associate { it.relativeTo(staged).invariantSeparatorsPath to NativeRuntimeBuild.hash(it) }.toSortedMap()
            NativeRuntimeBuild.write(staged.resolve("licenses/package.json"),mapOf("target" to target.name,"files" to files))
        }
    }
    tasks.register<Zip>("package${target.capital}Runtime") {
        group="native runtime";description="Package the fresh validated ${target.name} runtime and notices"
        dependsOn(stage);from(layout.buildDirectory.dir("native-package/${target.name}"))
        archiveBaseName.set("nativekit-runtime-${target.name}");destinationDirectory.set(layout.buildDirectory.dir("distributions"))
        isPreserveFileTimestamps=false;isReproducibleFileOrder=true
    }
}
