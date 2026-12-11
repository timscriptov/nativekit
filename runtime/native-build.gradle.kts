import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import java.util.Locale
import java.lang.Integer as JavaInteger
import java.lang.Short as JavaShort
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
                if(relative=="OPUS-PCM-LICENSE" || relative=="Cargo.toml" || relative=="Cargo.lock" || relative=="build.rs" || relative=="exports.txt" || relative.startsWith("src/") || relative.startsWith("include/") || relative.startsWith("vendor/"))
                    result["$module/$relative"]=hash(file)
            }
        }
        listOf("runtime/native-notices", "rhi/native/wasm-notices/registry", "text/native/wasm-notices/registry", "image/native/wasm-notices/registry").forEach { dir ->
            val base=File(root,dir)
            if(base.isDirectory)base.walkTopDown().filter(File::isFile).forEach { file -> result[file.relativeTo(root).invariantSeparatorsPath]=hash(file) }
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
    /** Exact registry attribution; no synthetic SPDX text or unpinned fallbacks. */
    fun collectNotices(project:org.gradle.api.Project, root:File, pkg:Map<*,*>, destination:File):Map<String,Any?> {
        val name=pkg["name"] as String;val version=pkg["version"] as String
        val source=pkg["source"] as? String;val origin=File(pkg["manifest_path"] as String).parentFile.canonicalFile
        val license=pkg["license"] as? String
        val licenseFile=(pkg["license_file"] as? String)?.let(::File)
        fun within(file:File, base:File)=file.canonicalFile.toPath().startsWith(base.canonicalFile.toPath())
        fun isLicense(file:File):Boolean {val n=file.name.uppercase();return n.startsWith("LICENSE")||n.startsWith("LICENCE")||n.startsWith("COPYING")||file.parentFile.name.equals("LICENSES",ignoreCase=true)}
        fun isNotice(file:File):Boolean {val n=file.name.uppercase();return isLicense(file)||n.contains("-LICENSE")||n.contains("-LICENCE")||n.startsWith("NOTICE")||n.startsWith("AUTHORS")||n.startsWith("COPYRIGHT")||n.startsWith("PATENTS")}
        val lock=File(root,"runtime/Cargo.lock").readText().split(Regex("(?m)^\\[\\[package]]\\r?$")).drop(1).map { block ->
            block.lineSequence().mapNotNull { line -> Regex("^([a-z_]+) = \"([^\"]*)\"$").matchEntire(line)?.destructured?.let { (k,v)->k to v } }.toMap()
        }
        var checksum:String?=null;var verifyEvidence:((File)->Unit)?=null;var gitRoot:File?=null
        if(source!=null && source.startsWith("registry+")) {
            val entry=lock.single {it["name"]==name&&it["version"]==version&&it["source"]==source}
            checksum=entry["checksum"]
            check(checksum?.matches(Regex("[0-9a-f]{64}"))==true){"Missing locked checksum: $name $version"}
            val registry=origin.parentFile.parentFile.parentFile
            val archiveFile=File(registry,"cache/${origin.parentFile.name}/$name-$version.crate")
            check(archiveFile.isFile && archiveFile.length() in 1L..536870912L && hash(archiveFile)==checksum){"Missing or mismatched locked registry archive: $name $version"}
            val stored=origin.resolve(".cargo-checksum.json")
            if(stored.isFile) {val packageHash=json(stored)["package"];check(packageHash==checksum){"Registry package checksum mismatch: $name $version"}}
            fun archiveMatches(file:File) {
                check(within(file,origin)){"Registry evidence escapes crate: $name $version"}
                val relative=file.canonicalFile.relativeTo(origin).invariantSeparatorsPath
                val output=ByteArrayOutputStream()
                project.exec {commandLine("tar","-xOzf",archiveFile.absolutePath,"$name-$version/$relative");standardOutput=output}
                check(output.toByteArray().contentEquals(file.readBytes())){"Registry evidence differs from locked archive: $name $version $relative"}
            }
            verifyEvidence=::archiveMatches
        } else if(source!=null && source.startsWith("git+")) {
            check(lock.count{it["name"]==name&&it["version"]==version&&it["source"]==source}==1){"Missing locked git dependency: $name $version"}
            val commit=source.substringAfterLast('#')
            check(commit.matches(Regex("[0-9a-f]{40}"))){"Missing locked git commit: $name $version"}
            val checkout=File(command(project,listOf("git","-C",origin.absolutePath,"rev-parse","--show-toplevel"))).canonicalFile
            gitRoot=checkout
            check(within(origin,checkout) && command(project,listOf("git","-C",checkout.absolutePath,"rev-parse","HEAD"))==commit){"Git dependency revision mismatch: $name $version"}
            fun gitMatches(file:File) {
                check(within(file,checkout)){"Git evidence escapes checkout: $name $version"}
                val relative=file.canonicalFile.relativeTo(checkout).invariantSeparatorsPath;val out=ByteArrayOutputStream()
                project.exec{commandLine("git","-C",checkout.absolutePath,"show","$commit:$relative");standardOutput=out}
                check(out.toByteArray().contentEquals(file.readBytes())){"Git evidence differs from locked commit: $name $version $relative"}
            }
            verifyEvidence=::gitMatches
        } else check(source==null){"Unsupported dependency source: $name $version"}
        verifyEvidence?.invoke(File(pkg["manifest_path"] as String))
        if(source?.startsWith("registry+")==true)origin.resolve(".cargo_vcs_info.json").takeIf(File::isFile)?.let{verifyEvidence?.invoke(it)}
        val candidates=origin.walkTopDown().maxDepth(3).filter{it.isFile&&isNotice(it)}.toMutableSet()
        fun isPrimary(file:File)=file==licenseFile || (isLicense(file) && (file.parentFile.canonicalFile==origin || file.parentFile.parentFile?.canonicalFile==origin && file.parentFile.name.equals("LICENSES",ignoreCase=true) || gitRoot!=null && file.parentFile.canonicalFile==gitRoot!!.canonicalFile || source==null && file.canonicalFile==File(root,"LICENSE").canonicalFile))
        if(licenseFile!=null) {
            val allowed=if(source==null)root else origin
            check(licenseFile.isFile && within(licenseFile,allowed)){"Invalid license_file: $name $version"}
            candidates.add(licenseFile)
        }
        if(candidates.none(::isPrimary)) gitRoot?.listFiles()?.filter { it.isFile&&isNotice(it) }?.let(candidates::addAll)
        if(candidates.none(::isPrimary) && source==null && name.startsWith("nativekit-") && license=="MIT") candidates.add(File(root,"LICENSE"))
        var supplied:File?=null
        if(candidates.none(::isPrimary)) {
            val dirs=listOf("runtime/native-notices/registry","rhi/native/wasm-notices/registry","text/native/wasm-notices/registry","image/native/wasm-notices/registry")
            val supplement=dirs.map{File(root,it)}.mapNotNull { base ->
                val candidate=File(base,"$name-$version");val proof=candidate.resolve("provenance.json")
                if(!proof.isFile)null else {
                    check(within(base,root)&&within(candidate,base)&&within(proof,candidate)&&proof.length() in 1L..1048576L){"Unsafe notice provenance: $name $version"}
                    candidate
                }
            }.firstOrNull() ?: error("Missing license evidence for compiled dependency $name $version")
            check(source?.startsWith("registry+")==true){"Supplement requires registry source: $name $version"}
            supplied=supplement
            val proof=json(supplement.resolve("provenance.json"));val vcs=json(origin.resolve(".cargo_vcs_info.json"));val commit=(vcs["git"] as? Map<*,*>)?.get("sha1")
            check(proof["crate"]==name&&proof["version"]==version&&proof["licenseExpression"]==license&&proof["registryChecksum"]==checksum&&proof["vcsCommit"]==commit&&commit is String&&commit.matches(Regex("[0-9a-f]{40}"))&&(proof["upstreamUrl"] as? String)?.let{it.startsWith("https://")&&it.contains(commit)}==true){"Invalid notice provenance: $name $version"}
            val files=proof["files"] as? Map<*,*> ?: error("Missing notice hashes: $name $version")
            check(files.isNotEmpty() && files.size<=256){ "Invalid notice inventory size: $name $version" }
            files.forEach { (relative,expected)->
                check(relative is String && relative.isNotBlank() && !File(relative).isAbsolute && relative.split('/','\\').none{it.isEmpty()||it=="."||it==".."} && expected is String && expected.matches(Regex("[0-9a-f]{64}"))){"Invalid notice path: $name $version"}
                val file=supplement.resolve(relative);check(file.isFile&&file.length() in 1L..16777216L&&within(file,supplement)&&hash(file)==expected){"Notice hash mismatch: $name $version"}
                file.copyTo(destination.resolve("upstream/$relative").also{it.parentFile.mkdirs()})
            }
            supplement.resolve("provenance.json").copyTo(destination.resolve("upstream/provenance.json").also{it.parentFile.mkdirs()})
        }
        check(!license.isNullOrBlank() || licenseFile!=null){"Missing license declaration: $name $version"}
        check(candidates.size<=1024){"Excess dependency notices: $name $version"}
        candidates.sortedBy{it.path}.forEach { file ->
            check(file.length() in 1L..16777216L){"Invalid dependency notice size: $name $version"}
            check(within(file, if(source==null)root else gitRoot?:origin)){"Notice path escapes source: $name $version"}
            verifyEvidence?.invoke(file)
            val relative=when {within(file,origin)->file.canonicalFile.relativeTo(origin).invariantSeparatorsPath;gitRoot!=null->"repository/"+file.canonicalFile.relativeTo(gitRoot!!.canonicalFile).invariantSeparatorsPath;else->"workspace/"+file.canonicalFile.relativeTo(root.canonicalFile).invariantSeparatorsPath}
            file.copyTo(destination.resolve(relative).also{it.parentFile.mkdirs()})
        }
        return mapOf("name" to name,"version" to version,"license" to license,"licenseFile" to licenseFile?.name,"authors" to pkg["authors"],"source" to (source?:"SDK source"),"registryChecksum" to checksum,"supplement" to (supplied!=null))
    }
    /** Locate an executable without invoking a shell or falling back to another toolchain. */
    fun executable(value:String):File {
        check(value.isNotBlank()){ "Missing MinGW tool path" }
        val input=File(value)
        val paths=if(input.isAbsolute || value.contains('/') || value.contains('\\')) listOf(input) else
            (System.getenv("PATH") ?: "").split(File.pathSeparatorChar).filter(String::isNotEmpty).map{File(it,value)}
        val candidates=paths.flatMap { file -> if(file.name.endsWith(".exe",ignoreCase=true)) listOf(file) else listOf(file,File(file.path+".exe")) }
        return candidates.firstOrNull{it.isFile&&it.canExecute()}?.absoluteFile?.normalize()
            ?: error("MinGW prerequisite executable not found: $value")
    }
    fun sibling(tool:File, name:String):File {
        val file=File(tool.parentFile,name)
        val candidates=if(name.endsWith(".exe",ignoreCase=true)) listOf(file) else listOf(file,File(file.path+".exe"))
        return candidates.firstOrNull{it.isFile&&it.canExecute()}?.absoluteFile?.normalize()
            ?: error("MinGW prerequisite sibling executable not found: $file; set the corresponding tool property")
    }
    fun mingwDefaults(cc:File, needCxx:Boolean, needAr:Boolean):Pair<File?,File?> {
        val original=cc.name;val suffix=if(original.endsWith(".exe",ignoreCase=true)) original.takeLast(4) else ""
        val stem=if(suffix.isEmpty())original else original.dropLast(4)
        val gcc=Regex("^(.*)gcc(-posix|-win32|-[0-9]+(?:\\.[0-9]+)*)?$").matchEntire(stem)
        if(gcc!=null) {
            val prefix=gcc.groupValues[1];val variant=gcc.groupValues[2]
            return (if(needCxx)sibling(cc,prefix+"g++"+variant+suffix) else null) to (if(needAr)sibling(cc,prefix+"ar"+suffix) else null)
        }
        val clang=Regex("^(.*)clang(-[0-9]+(?:\\.[0-9]+)*)?$").matchEntire(stem)
        check(clang!=null){ "Cannot derive MinGW tools from linker $cc; set explicit cxx and ar" }
        return (if(needCxx)sibling(cc,clang.groupValues[1]+"clang++"+clang.groupValues[2]+suffix) else null) to (if(needAr)sibling(cc,"llvm-ar"+suffix) else null)
    }
    fun mingwTarget(value:String)=value.startsWith("x86_64-") && (value.contains("mingw32") || value.contains("windows-gnu")) && !value.contains("msvc")
    fun toolInfo(project:org.gradle.api.Project, file:File, targetRequired:Boolean):Map<String,String> {
        val version=command(project,listOf(file.absolutePath,"--version")).lineSequence().firstOrNull().orEmpty()
        check(version.isNotBlank()){ "MinGW prerequisite tool has no version: $file" }
        val target=if(targetRequired)command(project,listOf(file.absolutePath,"-dumpmachine")) else ""
        check(!targetRequired || mingwTarget(target)){ "MinGW compiler is not Windows GNU x86-64: $file ($target)" }
        return mapOf("path" to file.canonicalPath,"invocationPath" to file.absolutePath,"sha256" to hash(file),"version" to version,"target" to target)
    }
    // Exact observed SDK imports, classified against Microsoft API requirements.
    // API-set contracts are explicit: unknown contracts remain an error.
    private val windowsSystemDlls=setOf("bcryptprimitives.dll","d3d11.dll","mmdevapi.dll","opengl32.dll","uiautomationcore.dll","advapi32.dll","bcrypt.dll","cfgmgr32.dll","combase.dll","comctl32.dll","crypt32.dll","dbghelp.dll","dnsapi.dll","gdi32.dll","iphlpapi.dll","kernel32.dll","msvcrt.dll","ntdll.dll","ole32.dll","oleaut32.dll","rpcrt4.dll","secur32.dll","setupapi.dll","shell32.dll","shlwapi.dll","ucrtbase.dll","user32.dll","userenv.dll","version.dll","winhttp.dll","winmm.dll","wintrust.dll","ws2_32.dll")
    private val windowsApiSets=setOf("api-ms-win-core-winrt-error-l1-1-0.dll","api-ms-win-core-file-l1-1-0.dll","api-ms-win-core-file-l1-2-0.dll","api-ms-win-core-synch-l1-1-0.dll","api-ms-win-core-synch-l1-2-0.dll","api-ms-win-core-processthreads-l1-1-0.dll","api-ms-win-core-processthreads-l1-1-1.dll","api-ms-win-core-heap-l1-1-0.dll","api-ms-win-core-memory-l1-1-0.dll","api-ms-win-core-handle-l1-1-0.dll","api-ms-win-core-libraryloader-l1-1-0.dll","api-ms-win-core-errorhandling-l1-1-0.dll","api-ms-win-core-string-l1-1-0.dll","api-ms-win-crt-runtime-l1-1-0.dll","api-ms-win-crt-stdio-l1-1-0.dll","api-ms-win-crt-heap-l1-1-0.dll","api-ms-win-crt-string-l1-1-0.dll","api-ms-win-crt-math-l1-1-0.dll","api-ms-win-crt-convert-l1-1-0.dll","api-ms-win-crt-locale-l1-1-0.dll","api-ms-win-crt-time-l1-1-0.dll","api-ms-win-crt-environment-l1-1-0.dll","api-ms-win-crt-filesystem-l1-1-0.dll","api-ms-win-crt-utility-l1-1-0.dll")
    fun windowsSystem(name:String):Boolean = name in windowsSystemDlls || name in windowsApiSets
    fun dllName(value:String):String {
        check(value.matches(Regex("[A-Za-z0-9_+.-]{1,128}\\.dll",RegexOption.IGNORE_CASE)) && !value.contains("..")){"Invalid PE DLL import name"}
        return value.lowercase(Locale.ROOT)
    }
    /** Independently inspect machine, PE32+ and import/delay directory before objdump parsing. */
    fun peHeader(file:File):Pair<Boolean,Boolean> = RandomAccessFile(file,"r").use { input ->
        fun u16():Int=JavaShort.toUnsignedInt(JavaShort.reverseBytes(input.readShort()))
        fun u32():Long=JavaInteger.toUnsignedLong(JavaInteger.reverseBytes(input.readInt()))
        check(input.length() in 256L..536870912L && u16()==0x5a4d){"Invalid PE file: ${file.name}"}
        input.seek(0x3c);val offset=u32();check(offset in 64L..1048576L && offset+264<=input.length()){ "Invalid PE header offset: ${file.name}" }
        input.seek(offset);check(u32()==0x4550L && u16()==0x8664){"Expected x86-64 PE: ${file.name}"}
        input.seek(offset+20);val optionalSize=u16();val characteristics=u16();check(optionalSize>=240 && (characteristics and 0x2000)!=0){"Expected PE32+ DLL: ${file.name}"}
        input.seek(offset+24);check(u16()==0x20b){"Expected PE32+ DLL: ${file.name}"}
        input.seek(offset+24+108);val count=u32();check(count<=16){"Invalid PE data-directory count"}
        fun directory(index:Int):Boolean { if(count<=index)return false;input.seek(offset+24+112+index*8L);val address=u32();val size=u32();check((address==0L)==(size==0L)){"Malformed PE data directory"};return address!=0L }
        directory(1) to directory(13)
    }
    fun peImports(dump:String,hasImports:Boolean):List<String> {
        val matches=Regex("(?mi)^\\s*DLL Name:\\s*([^\\s]+)\\s*$").findAll(dump).map{dllName(it.groupValues[1])}.toList()
        check(matches.size<=256 && (!hasImports || matches.isNotEmpty()) && (hasImports || matches.isEmpty())){"Unparseable PE import table"}
        return matches.distinct().sorted()
    }
    fun mingwClosure(project:org.gradle.api.Project, rootBinary:File, info:Map<String,Any?>, objdump:String):List<Map<String,Any>> {
        val tools=info["windowsTools"] as? Map<*,*> ?: error("Missing MinGW compiler provenance")
        val compilers=listOf("cc","cxx").map { key ->
            val entry=tools[key] as? Map<*,*> ?: error("Missing MinGW $key provenance")
            val tool=File(entry["invocationPath"] as String);check(tool.isFile&&tool.canonicalPath==entry["path"]&&hash(tool)==entry["sha256"]){"MinGW $key changed since build"};tool
        }
        val queue=ArrayDeque<Pair<File,Int>>();queue.add(rootBinary to 0)
        val seen=mutableSetOf(rootBinary.name.lowercase(Locale.ROOT));val entries=mutableListOf<Map<String,Any>>()
        while(queue.isNotEmpty()) {
            val (file,depth)=queue.removeFirst();check(depth<=32 && seen.size<=64){"PE dependency closure exceeds bound"}
            val (imports,delay)=peHeader(file);check(!delay){"Delay-import PE dependencies require explicit support: ${file.name}"}
            val dump=command(project,listOf(objdump,"-p",file.absolutePath));val dependencies=peImports(dump,imports)
            if(file!=rootBinary)entries+=mapOf("name" to file.name.lowercase(Locale.ROOT),"path" to file.canonicalPath,"sha256" to hash(file),"imports" to dependencies)
            for(name in dependencies) {
                if(windowsSystem(name)||!seen.add(name))continue
                check(seen.size<=64){"PE dependency closure exceeds bound"}
                check(name in setOf("libstdc++-6.dll","libgcc_s_seh-1.dll","libwinpthread-1.dll","libatomic-1.dll","libssp-0.dll","libgomp-1.dll")){"Unrecognised non-system PE dependency: $name"}
                val candidates=compilers.mapNotNull { cc ->
                    val found=command(project,listOf(cc.absolutePath,"-print-file-name=$name"))
                    val candidate=File(found)
                    if(!candidate.isAbsolute || !candidate.isFile)null else {
                        val canonical=candidate.canonicalFile;val prefix=cc.canonicalFile.parentFile.parentFile.canonicalFile.toPath()
                        check(canonical.toPath().startsWith(prefix) && canonical.name.equals(name,ignoreCase=true)){"Resolved runtime DLL escapes its toolchain: $name"}
                        canonical
                    }
                }.distinctBy { it.canonicalPath }
                check(candidates.size==1){"Missing or conflicting compiler-resolved runtime DLL: $name"}
                queue.add(candidates.single() to depth+1)
            }
        }
        return entries.sortedBy { it["name"] as String }
    }
    fun copyMingwNotices(directory:File, staged:File, closure:List<Map<*,*>>, info:Map<String,Any?>) {
        val proofFile=directory.resolve("provenance.json");check(proofFile.isFile && proofFile.length() in 1L..1048576L && proofFile.canonicalFile.toPath().startsWith(directory.canonicalFile.toPath())){"Missing MinGW notice provenance"}
        val proof=json(proofFile);val tools=info["windowsTools"] as Map<*,*>
        val cc=tools["cc"] as Map<*,*>;val cxx=tools["cxx"] as Map<*,*>
        check(proof["ccSha256"]==cc["sha256"] && proof["cxxSha256"]==cxx["sha256"] && (proof["upstreamUrl"] as? String)?.startsWith("https://")==true && !(proof["packageVersion"] as? String).isNullOrBlank()){ "MinGW notice toolchain provenance mismatch" }
        val dlls=proof["dlls"] as? Map<*,*> ?: error("Missing MinGW runtime DLL hashes")
        closure.forEach { check(dlls[it["name"]]==it["sha256"]){"MinGW notice DLL provenance mismatch: ${it["name"]}"} }
        val files=proof["files"] as? Map<*,*> ?: error("Missing MinGW notice file hashes")
        check(files.isNotEmpty() && files.size<=128){"Invalid MinGW notice inventory"}
        for(key in listOf("licenseFiles","runtimeExceptionFiles","attributionFiles")) {
            val values=proof[key] as? List<*> ?: error("Missing MinGW $key")
            check(values.isNotEmpty() && values.all{it is String && files.containsKey(it)}){"Invalid MinGW $key"}
        }
        val output=staged.resolve("licenses/mingw");output.mkdirs()
        var noticeBytes=0L
        val noticePaths=mutableSetOf<String>()
        files.forEach { (relative,expected)->
            check(relative is String && relative.isNotBlank() && !relative.equals("provenance.json",ignoreCase=true) && !relative.contains('\\') && !relative.contains(':') && noticePaths.add(relative.lowercase(Locale.ROOT)) && !File(relative).isAbsolute && relative.split('/','\\').none{it.isEmpty()||it=="."||it==".."} && expected is String && expected.matches(Regex("[0-9a-f]{64}"))){"Invalid MinGW notice file"}
            val file=directory.resolve(relative);check(file.isFile && file.length() in 1L..16777216L && file.canonicalFile.toPath().startsWith(directory.canonicalFile.toPath()) && hash(file)==expected){"MinGW notice file hash mismatch"}
            noticeBytes+=file.length();check(noticeBytes<=67108864L){"MinGW notice inventory exceeds size bound"}
            file.copyTo(output.resolve(relative).also{it.parentFile.mkdirs()})
        }
        proofFile.copyTo(output.resolve("provenance.json"))
    }
    fun fileNames(t:Target)=when(t.kind){"ios"->listOf("libnativekit_runtime.a");"macos"->listOf("libnativekit_runtime.a","libnativekit_runtime.dylib");"windows"->listOf("nativekit_runtime.dll");else->listOf("libnativekit_runtime.so")}
}

// Pure parser/security fixtures: synthetic metadata only, never a PE execution proof.
tasks.register("verifyMingwPeParserFixtures") {
    group="verification"
    doLast {
        val fixtureRoot=temporaryDir
        check(fixtureRoot.deleteRecursively() && fixtureRoot.mkdirs()){ "Cannot reset synthetic PE fixtures" }
        fun rejected(block:()->Unit) { check(runCatching(block).isFailure){"Malformed PE fixture unexpectedly accepted"} }
        check(NativeRuntimeBuild.peImports("DLL Name: KERNEL32.dll\n DLL Name: libstdc++-6.dll\n",true)==listOf("kernel32.dll","libstdc++-6.dll"))
        check(NativeRuntimeBuild.windowsSystem("kernel32.dll") && NativeRuntimeBuild.windowsSystem("api-ms-win-core-file-l1-1-0.dll"))
        check(setOf("bcryptprimitives.dll","d3d11.dll","mmdevapi.dll","opengl32.dll","uiautomationcore.dll","api-ms-win-core-winrt-error-l1-1-0.dll").all(NativeRuntimeBuild::windowsSystem))
        check(!NativeRuntimeBuild.windowsSystem("libstdc++-6.dll"))
        check(!NativeRuntimeBuild.windowsSystem("api-ms-win-unrecognized-l1-1-0.dll"))
        rejected { NativeRuntimeBuild.dllName("../kernel32.dll") }
        rejected { NativeRuntimeBuild.peImports("DLL Name: ../evil.dll",true) }
        rejected { NativeRuntimeBuild.peImports("no parsed DLLs",true) }
        val file=temporaryDir.resolve("synthetic.dll")
        fun fixture(machine:Int=0x8664,delay:Boolean=false) {
            val bytes=ByteArray(1024);val b=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            b.putShort(0,0x5a4d.toShort());b.putInt(0x3c,0x80);b.putInt(0x80,0x4550)
            b.putShort(0x84,machine.toShort());b.putShort(0x94,240.toShort());b.putShort(0x96,0x2000.toShort())
            b.putShort(0x98,0x20b.toShort());b.putInt(0x98+108,16);b.putInt(0x98+112+8,0x200);b.putInt(0x98+112+12,32)
            if(delay){b.putInt(0x98+112+13*8,0x300);b.putInt(0x98+112+13*8+4,32)}
            file.writeBytes(bytes)
        }
        fixture();check(NativeRuntimeBuild.peHeader(file)==(true to false))
        fixture(delay=true);check(NativeRuntimeBuild.peHeader(file)==(true to true))
        fixture(machine=0x14c);rejected { NativeRuntimeBuild.peHeader(file) }
        val noticeDir=temporaryDir.resolve("notice-input").apply{mkdirs()}
        val license=noticeDir.resolve("license.txt").apply{writeText("synthetic notice fixture")}
        val sha=NativeRuntimeBuild.hash(license);val cc="a".repeat(64);val cxx="b".repeat(64);val dll="c".repeat(64)
        val info=mapOf<String,Any?>("windowsTools" to mapOf("cc" to mapOf("sha256" to cc),"cxx" to mapOf("sha256" to cxx)))
        val closure=listOf(mapOf<String,Any?>("name" to "libstdc++-6.dll","sha256" to dll))
        fun proof(path:String, hash:String) = mapOf("ccSha256" to cc,"cxxSha256" to cxx,"upstreamUrl" to "https://example.invalid/toolchain", "packageVersion" to "fixture", "dlls" to mapOf("libstdc++-6.dll" to dll),"files" to mapOf(path to hash),"licenseFiles" to listOf(path),"runtimeExceptionFiles" to listOf(path),"attributionFiles" to listOf(path))
        NativeRuntimeBuild.write(noticeDir.resolve("provenance.json"),proof("license.txt",sha))
        NativeRuntimeBuild.copyMingwNotices(noticeDir,temporaryDir.resolve("valid"),closure,info)
        license.writeText("tampered")
        rejected { NativeRuntimeBuild.copyMingwNotices(noticeDir,temporaryDir.resolve("tamper"),closure,info) }
        NativeRuntimeBuild.write(noticeDir.resolve("provenance.json"),proof("../escape",sha))
        rejected { NativeRuntimeBuild.copyMingwNotices(noticeDir,temporaryDir.resolve("traversal"),closure,info) }
    }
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
            var windowsTools:Map<String,Map<String,String>>?=null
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
            } else if(target.name=="mingwX64") {
                val cc=NativeRuntimeBuild.executable(configured ?: "x86_64-w64-mingw32-gcc")
                val ccInfo=NativeRuntimeBuild.toolInfo(project,cc,true)
                val cxxProperty=providers.gradleProperty("nativekit.runtime.mingwX64.cxx").orNull
                val arProperty=providers.gradleProperty("nativekit.runtime.mingwX64.ar").orNull
                val defaults=if(cxxProperty==null || arProperty==null) NativeRuntimeBuild.mingwDefaults(cc,cxxProperty==null,arProperty==null) else null
                val cxx=cxxProperty?.let(NativeRuntimeBuild::executable) ?: checkNotNull(checkNotNull(defaults).first)
                val ar=arProperty?.let(NativeRuntimeBuild::executable) ?: checkNotNull(checkNotNull(defaults).second)
                val cxxInfo=NativeRuntimeBuild.toolInfo(project,cxx,true)
                check(ccInfo["target"]==cxxInfo["target"]){"MinGW C and C++ compilers target different triples"}
                val arInfo=NativeRuntimeBuild.toolInfo(project,ar,false)
                windowsTools=mapOf("cc" to ccInfo,"cxx" to cxxInfo,"ar" to arInfo)
                val key=target.triple.replace('-','_')
                environment["CARGO_TARGET_${target.triple.uppercase().replace('-','_')}_LINKER"]=cc.absolutePath
                environment["CC_$key"]=cc.absolutePath;environment["CXX_$key"]=cxx.absolutePath;environment["AR_$key"]=ar.absolutePath
            } else {
                val linker=configured ?: when(target.name){"linuxArm64"->"aarch64-linux-gnu-gcc";else->"cc"}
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
            windowsTools?.forEach { (name,info) ->
                val tool=File(checkNotNull(info["invocationPath"]))
                check(tool.isFile && tool.canonicalPath==info["path"] && NativeRuntimeBuild.hash(tool)==info["sha256"]){"MinGW $name changed during runtime build"}
            }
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
            NativeRuntimeBuild.write(dir.resolve("build.json"),mapOf("target" to target.name,"triple" to target.triple,"rustc" to rustc,"cargoArgs" to args.drop(2),"buildEnvironment" to environment.filterKeys{it!="CARGO_TARGET_DIR"},"sources" to sources,"files" to hashes,"compiled" to compiled,"ndk" to ndk?.canonicalPath,"ndkVersion" to ndkVersion,"windowsTools" to windowsTools))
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
                val objdump=NativeRuntimeBuild.executable(providers.gradleProperty("nativekit.runtime.objdump").orElse("x86_64-w64-mingw32-objdump").get())
                details["windowsObjdump"]=NativeRuntimeBuild.toolInfo(project,objdump,false)
                details["windowsDependencyClosure"]=NativeRuntimeBuild.mingwClosure(project,binary,info,objdump.absolutePath)
                details["windowsRootImports"]=NativeRuntimeBuild.peImports(dump,NativeRuntimeBuild.peHeader(binary).first)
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
            if(target.kind=="windows") {
                val closure=(inspection["windowsDependencyClosure"] as? List<*>)?.map{it as Map<*,*>} ?: error("Missing validated Windows DLL closure")
                val objdump=NativeRuntimeBuild.executable(providers.gradleProperty("nativekit.runtime.objdump").orElse("x86_64-w64-mingw32-objdump").get())
                check(inspection["windowsObjdump"]==NativeRuntimeBuild.toolInfo(project,objdump,false)){"Windows objdump changed after validation"}
                check(closure==NativeRuntimeBuild.mingwClosure(project,built.resolve("nativekit_runtime.dll"),info,objdump.absolutePath)){"Windows DLL closure changed after validation"}
                if(closure.isNotEmpty()) {
                    val path=providers.gradleProperty("nativekit.runtime.mingwX64.runtimeNotices").orNull ?: error("Set nativekit.runtime.mingwX64.runtimeNotices to verified toolchain license evidence")
                    val notices=File(path);check(notices.isAbsolute && notices.isDirectory){"MinGW notice directory must be absolute and available"}
                    NativeRuntimeBuild.copyMingwNotices(notices,staged,closure,info)
                }
                closure.forEach { entry ->
                    val file=File(entry["path"] as String);check(file.isFile && NativeRuntimeBuild.hash(file)==entry["sha256"]){"Windows runtime DLL changed before staging"}
                    val targetFile=lib.resolve(entry["name"] as String)
                    file.copyTo(targetFile)
                    check(NativeRuntimeBuild.hash(targetFile)==entry["sha256"]){"Staged Windows runtime DLL hash mismatch"}
                }
            }
            val metadata=NativeRuntimeBuild.json(built.resolve("cargo-metadata.json"))
            val packages=metadata["packages"] as List<*>
            val compiled=(info["compiled"] as List<*>).toSet()
            check(packages.map{(it as Map<*,*>)["id"]}.containsAll(compiled)){"Missing compiled dependency metadata"}
            val notices=mutableListOf<Map<String,Any?>>()
            packages.map{it as Map<*,*>}.filter{it["id"] in compiled}.sortedBy{it["name"].toString()+it["version"].toString()}.forEach { pkg ->
                val name=pkg["name"] as String;val version=pkg["version"] as String
                notices+=NativeRuntimeBuild.collectNotices(project,root,pkg,staged.resolve("licenses/crates/$name-$version"))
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
            File(root,"media/native/OPUS-PCM-LICENSE").copyTo(staged.resolve("licenses/OPUS-PCM-LICENSE").also { it.parentFile.mkdirs() })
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
