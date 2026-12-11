package com.mcal.nativekit.gradle

import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import java.io.File
import java.security.MessageDigest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipFile

/** Verifies the SDK release pin and the artifact's complete manifest before publishing any file. */
@CacheableTask
public abstract class PrepareWebViewHelper : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) public abstract val archives: ConfigurableFileCollection
    /** Android only: selected NDK source.properties and matching target libc++_shared.so. */
    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE) public abstract val androidRuntimeFiles: ConfigurableFileCollection
    @get:Input public abstract val requested: Property<Boolean>
    @get:Input public abstract val sha256: Property<String>
    @get:Input public abstract val target: Property<String>
    @get:Input public abstract val sdkVersion: Property<String>
    @get:Input @get:Optional public abstract val androidAbi: Property<String>
    @get:InputDirectory @get:Optional @get:PathSensitive(PathSensitivity.RELATIVE) public abstract val rootRuntime: DirectoryProperty
    @get:OutputDirectory public abstract val directory: DirectoryProperty
    init { requested.convention(true) }
    @TaskAction public fun unpack() {
        if (!requested.get()) { project.delete(directory); return }
        val name = target.get()
        val android = name.startsWith("androidNative")
        val linux = name.startsWith("linux")
        val windows = name == "mingwX64"
        require(name in setOf("androidNativeArm64", "androidNativeX64", "linuxX64", "linuxArm64", "mingwX64")) { "Invalid WebView helper target" }
        val abi = when (name) { "androidNativeArm64" -> "arm64-v8a"; "androidNativeX64" -> "x86_64"; else -> null }
        if (android) require(androidAbi.orNull == abi) { "WebView Android ABI mismatch" }
        val expectedArch = if (name == "androidNativeArm64" || name == "linuxArm64") "aarch64" else "x86_64"
        val library = if (windows) "nativekit_webview.dll" else "libnativekit_webview.so"
        val binaryPath = "lib/$library"
        val file = archives.files.singleOrNull() ?: error("Exactly one pinned WebView helper archive is required")
        require(file.length() in 1..192L * 1024 * 1024) { "WebView helper archive exceeds size limit" }
        val archiveDigest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input -> val buf = ByteArray(65536); while (true) { val n = input.read(buf); if (n < 0) break; archiveDigest.update(buf, 0, n) } }
        check(archiveDigest.digest().hex() == sha256.get()) { "NativeKit WebView helper checksum mismatch" }
        val required = checkNotNull(javaClass.getResourceAsStream("/nativekit/webview/exports.txt")) { "Missing SDK WebView export contract" }
            .bufferedReader().useLines { lines -> lines.map(String::trim).filter { it.isNotEmpty() && !it.startsWith('#') && (linux || it.startsWith("nk_webview_")) }.sorted().toList() }
        val stage = File(temporaryDir, "webview").apply { deleteRecursively(); mkdirs() }
        try { ZipFile(file).use { zip ->
            val entries = ArrayList<java.util.zip.ZipEntry>()
            val enumerator = zip.entries()
            while (enumerator.hasMoreElements()) {
                val entry = enumerator.nextElement()
                if (!entry.isDirectory) {
                    require(entries.size < 2048) { "Invalid WebView archive entry count" }
                    entries.add(entry)
                }
            }
            require(entries.isNotEmpty()) { "Invalid WebView archive entry count" }
            val folded = mutableSetOf<String>()
            entries.forEach { entry ->
                val path = entry.name
                require(path.length in 1..2048 && !path.contains('\\') && path.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Invalid WebView archive path" }
                require(folded.add(path.lowercase(Locale.ROOT))) { "Duplicate WebView archive path" }
                require(entry.size in 0..128L * 1024 * 1024) { "Invalid WebView entry size" }
            }
            val manifestEntry = entries.singleOrNull { it.name == "metadata/manifest.json" } ?: error("WebView helper manifest is missing")
            fun small(entry: java.util.zip.ZipEntry): ByteArray = zip.getInputStream(entry).use { input ->
                input.readNBytes(1024 * 1024 + 1).also { require(it.size <= 1024 * 1024) { "WebView metadata exceeds 1 MiB" } }
            }
            fun json(bytes: ByteArray): Map<*, *> {
                val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                val text = decoder.decode(ByteBuffer.wrap(bytes)).toString()
                return JsonSlurper().parseText(text) as? Map<*, *> ?: error("Invalid WebView metadata")
            }
            val manifest = json(small(manifestEntry))
            check((manifest["formatVersion"] as? Number)?.toInt() == 1 && manifest["target"] == name && manifest["version"] == sdkVersion.get() &&
                manifest["artifactId"] == "runtime-webview-${name.lowercase(Locale.ROOT)}") { "WebView artifact identity mismatch" }
            val abiInfo = manifest["abi"] as? Map<*, *> ?: error("Missing WebView ABI metadata")
            check((abiInfo["webview"] as? Number)?.toInt() == 1 && (abiInfo["pointerBits"] as? Number)?.toInt() == 64 &&
                (if (linux) (abiInfo["gtkHost"] as? Number)?.toInt() == 1 else abiInfo["gtkHost"] == null)) { "Incompatible WebView helper ABI" }
            check((abiInfo["requiredExports"] as? List<*>) == required) { "WebView helper export contract mismatch" }
            val binary = manifest["binary"] as? Map<*, *> ?: error("Missing WebView binary metadata")
            check(binary["architecture"] == expectedArch && binary["format"] == (if (windows) "PE32+" else "ELF64")) { "Wrong WebView helper architecture or format" }
            check((binary["exports"] as? List<*>)?.containsAll(required) == true && manifest["bundledNativeFiles"] == listOf(binaryPath)) { "WebView helper exports or bundled native files differ" }
            val nativeDependencies = binary["nativeDependencies"] as? List<*> ?: error("WebView native dependencies are missing")
            check(nativeDependencies.all { it is String && it.isNotBlank() } && (!android || "libc++_shared.so" in nativeDependencies)) { "WebView native dependency metadata is invalid" }
            val external = manifest["externalRequirements"] as? List<*> ?: error("WebView external requirements are missing")
            check(external.isNotEmpty() && external.all { it is String && it.isNotBlank() }) { "WebView external requirements are invalid" }
            val declared = manifest["entries"] as? Map<*, *> ?: error("Missing WebView entry manifest")
            check(declared.keys == entries.map { it.name }.filter { it != "metadata/manifest.json" }.toSet()) { "WebView manifest entries differ from archive" }
            var total = 0L
            for (entry in entries) {
                if (entry === manifestEntry) continue
                val info = declared[entry.name] as? Map<*, *> ?: error("Missing WebView entry record")
                val size = (info["size"] as? Number)?.toLong() ?: error("Missing WebView entry size")
                val hash = info["sha256"] as? String ?: error("Missing WebView entry checksum")
                check(size == entry.size && size in 0..128L * 1024 * 1024 && hash.matches(Regex("[0-9a-f]{64}"))) { "Invalid WebView entry metadata" }
                total += size; check(total <= 256L * 1024 * 1024) { "WebView archive exceeds expanded size limit" }
                val destination = when {
                    entry.name == binaryPath && android -> File(stage, "jni/$abi/$library")
                    entry.name == binaryPath && windows -> File(stage, library)
                    entry.name == binaryPath -> File(stage, "lib/$library")
                    entry.name.startsWith("notices/") && android -> File(stage, "assets/licenses/nativekit/$abi/webview/${entry.name}")
                    entry.name.startsWith("notices/") -> File(stage, "resources/licenses/nativekit/webview/${entry.name}")
                    else -> null
                }
                destination?.parentFile?.mkdirs()
                val digest = MessageDigest.getInstance("SHA-256"); var count = 0L
                val output = destination?.outputStream()
                try { zip.getInputStream(entry).use { input ->
                    val buffer = ByteArray(65536)
                    while (true) { val n = input.read(buffer); if (n < 0) break; count += n; check(count <= size); digest.update(buffer, 0, n); output?.write(buffer, 0, n) }
                } } finally { output?.close() }
                check(count == size && digest.digest().hex() == hash) { "WebView archive entry checksum mismatch" }
            }
            val exportEntry = entries.singleOrNull { it.name == "metadata/exports.txt" } ?: error("Missing WebView export manifest")
            check(small(exportEntry).toString(Charsets.UTF_8).lineSequence().filter { it.isNotBlank() }.toList() == required) { "WebView exports metadata differs" }
            check(entries.any { it.name == binaryPath } && listOf("notices/NativeKit-LICENSE.txt", "notices/NativeKit-ORIGIN.txt", "notices/EXTERNAL-DEPENDENCIES.txt").all { requiredPath -> entries.any { it.name == requiredPath } } &&
                (!windows || entries.any { it.name == "notices/WEBVIEW2-LICENSE.txt" })) { "Incomplete WebView artifact" }
            fun metadata(path: String): Map<*, *> = json(small(entries.singleOrNull { it.name == path } ?: error("Missing $path")))
            val build = metadata("metadata/build-info.json")
            check((build["formatVersion"] as? Number)?.toInt() == 1 && build["target"] == name && build["binaryInspection"] == binary &&
                build["librarySha256"] == (declared[binaryPath] as? Map<*, *>)?.get("sha256") && metadata("metadata/abi.json") == abiInfo) { "WebView build provenance mismatch" }
            val sources = build["sourceSha256"] as? Map<*, *> ?: error("WebView source provenance missing")
            check(sources.isNotEmpty() && sources.all { (path, hash) ->
                path is String && hash is String && (declared["metadata/source/$path"] as? Map<*, *>)?.get("sha256") == hash
            } && declared.keys.filterIsInstance<String>().filter { it.startsWith("metadata/source/") }.toSet() == sources.keys.map { "metadata/source/$it" }.toSet()) { "WebView source hashes do not match packaged provenance" }
            if (android) check((build["androidMinimumApi"] as? Number)?.toInt() == 26 && build["ndkRevision"] is String) { "Android WebView helper must match the SDK minimum API 26 and declare its NDK" }
            val packagedBinary = when { android -> File(stage, "jni/$abi/$library"); windows -> File(stage, library); else -> File(stage, "lib/$library") }
            checkWebViewBinary(packagedBinary, expectedArch, windows, android)
            if (android && "libc++_shared.so" in nativeDependencies) {
                val files = androidRuntimeFiles.files
                val properties = files.singleOrNull { it.name == "source.properties" } ?: error("Matching Android NDK source.properties is required for WebView C++ runtime")
                val cpp = files.singleOrNull { it.name == "libc++_shared.so" } ?: error("Matching Android NDK libc++_shared.so is required")
                val notice = files.singleOrNull { it.name == "NOTICE" } ?: error("Android NDK license notice is required")
                val installed = Properties().apply { properties.inputStream().use(::load) }.getProperty("Pkg.Revision")?.trim()
                check(installed == build["ndkRevision"]) { "WebView helper NDK revision does not match the Android C++ runtime" }
                check(cpp.length() in 1..128L * 1024 * 1024) { "Invalid Android C++ runtime" }
                checkWebViewBinary(cpp, expectedArch, false, true)
                rootRuntime.orNull?.asFile?.resolve("cpp/${abi}")?.takeIf(File::isDirectory)?.let { root ->
                    requireMatchingAndroidCpp(root.resolve("libc++_shared.so"),root.resolve("NDK-NOTICE.txt"),root.resolve("revision.txt").readText().trim(),cpp,notice,checkNotNull(installed))
                }
                cpp.copyTo(File(stage, "jni/$abi/libc++_shared.so"), overwrite = true)
                check(notice.length() in 1..16L * 1024 * 1024) { "Invalid Android NDK license notice" }
                notice.copyTo(File(stage, "assets/licenses/nativekit/$abi/webview/NDK-NOTICE.txt").apply { parentFile.mkdirs() }, overwrite = true)
            }
            project.sync { it.from(stage); it.into(directory) }
        } } finally { stage.deleteRecursively() }
    }
}
private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

internal fun androidWebViewNdkFiles(ndk: File, abi: String): List<File> {
    val host = System.getProperty("os.name").lowercase(Locale.ROOT)
    val prefix = when { host.contains("linux") -> "linux-"; host.contains("mac") -> "darwin-"; host.contains("windows") -> "windows-"; else -> error("Android NDK is unsupported on this host") }
    val prebuilt = File(ndk, "toolchains/llvm/prebuilt").listFiles()?.filter { it.isDirectory && it.name.startsWith(prefix) }.orEmpty()
    check(prebuilt.size == 1) { "Expected one installed Android NDK toolchain for $prefix" }
    val triple = when (abi) { "arm64-v8a" -> "aarch64-linux-android"; "x86_64" -> "x86_64-linux-android"; else -> error("Unsupported Android ABI") }
    val files = listOf(File(ndk, "source.properties"), File(prebuilt.single(), "sysroot/usr/lib/$triple/libc++_shared.so"), File(ndk, "NOTICE"))
    check(files.all { it.isFile }) { "Android NDK is missing its C++ runtime or license notice" }
    return files
}

internal fun requireMatchingAndroidCpp(root: File, rootNotice: File, rootRevision: String, helper: File, helperNotice: File, helperRevision: String) {
    check(rootRevision.isNotBlank() && rootRevision == helperRevision) { "Android C++ runtime NDK revisions conflict" }
    fun hash(file:File):ByteArray { check(file.isFile && file.length() in 1..128L*1024*1024);val digest=MessageDigest.getInstance("SHA-256");file.inputStream().buffered().use { input -> val bytes=ByteArray(65536);while(true){val n=input.read(bytes);if(n<0)break;digest.update(bytes,0,n)} };return digest.digest() }
    check(hash(root).contentEquals(hash(helper))) { "Android C++ runtime binaries conflict" }
    check(hash(rootNotice).contentEquals(hash(helperNotice))) { "Android C++ runtime notices conflict" }
}

/** Read DT_NEEDED from bounded ELF64 program headers, without relying on host binutils. */
internal fun androidElfDependencies(file: File): Set<String> = java.io.RandomAccessFile(file,"r").use { input ->
    fun read(at:Long,size:Int):ByteBuffer {
        check(at>=0 && size>=0 && at<=input.length()-size){"Truncated ELF data"}
        return ByteBuffer.wrap(ByteArray(size).also{input.seek(at);input.readFully(it)}).order(ByteOrder.LITTLE_ENDIAN)
    }
    val header=read(0,64);val base=header.getLong(32);val stride=header.getShort(54).toInt() and 65535;val count=header.getShort(56).toInt() and 65535
    check(base>=0 && stride>=56 && count in 1..1024){"Invalid ELF program table"}
    data class Segment(val offset:Long,val address:Long,val size:Long)
    val loads=mutableListOf<Segment>();var dynamic:Segment?=null
    repeat(count) { i ->
        val at=base+i.toLong()*stride;check(at>=base){"ELF program table overflow"};val p=read(at,56)
        val kind=p.getInt(0);val segment=Segment(p.getLong(8),p.getLong(16),p.getLong(32))
        check(segment.offset>=0 && segment.address>=0 && segment.size>=0 && segment.offset<=input.length()-segment.size){"Invalid ELF segment"}
        if(kind==1)loads+=segment else if(kind==2){check(dynamic==null){"Duplicate ELF dynamic table"};dynamic=segment}
    }
    val table=dynamic ?: error("Missing ELF dynamic table");check(table.size in 16L..1048576L && table.size%16==0L)
    var strings:Long?=null;var size:Long?=null;val indices=mutableListOf<Long>();var terminated=false
    repeat((table.size/16).toInt()) { i -> if(!terminated) {
        val entry=read(table.offset+i.toLong()*16,16);val tag=entry.getLong(0);val value=entry.getLong(8)
        when(tag){0L->terminated=true;1L->indices+=value;5L->strings=value;10L->size=value}
    } }
    check(terminated && strings!=null && size!=null && size!! in 1L..1048576L){"Invalid ELF dynamic strings"}
    val address=strings!!;val length=size!!
    val load=loads.singleOrNull { address>=it.address && address-it.address<=it.size && length<=it.size-(address-it.address) } ?: error("ELF string table is not mapped")
    val data=read(load.offset+(address-load.address),length.toInt()).array()
    indices.map { index ->
        check(index in 0L until length){"Invalid ELF dependency offset"};var end=index.toInt();while(end<data.size && data[end]!=0.toByte())end++
        check(end<data.size && end-index.toInt() in 1..1024){"Invalid ELF dependency"}
        data.copyOfRange(index.toInt(),end).toString(Charsets.US_ASCII)
    }.toSet()
}

internal fun checkWebViewBinary(file: File, architecture: String, windows: Boolean, android: Boolean) {
    java.io.RandomAccessFile(file, "r").use { input ->
        fun read(offset: Long, size: Int): ByteBuffer {
            check(offset >= 0 && size >= 0 && offset <= input.length() - size) { "Truncated WebView native binary" }
            val bytes = ByteArray(size); input.seek(offset); input.readFully(bytes)
            return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        }
        val header = read(0, 64)
        if (windows) {
            check(header.get(0) == 77.toByte() && header.get(1) == 90.toByte()) { "Invalid WebView PE binary" }
            val pe = header.getInt(0x3c).toLong() and 0xffffffffL
            val info = read(pe, 26)
            check(info.getInt(0) == 0x4550 && (info.getShort(4).toInt() and 0xffff) == 0x8664 &&
                (info.getShort(22).toInt() and 0x2000) != 0 && (info.getShort(24).toInt() and 0xffff) == 0x20b) { "Invalid WebView PE architecture" }
        } else {
            check(header.get(0) == 127.toByte() && header.get(1) == 69.toByte() && header.get(2) == 76.toByte() &&
                header.get(3) == 70.toByte() && header.get(4) == 2.toByte() && header.get(5) == 1.toByte() &&
                (header.getShort(16).toInt() and 0xffff) == 3 && (header.getShort(18).toInt() and 0xffff) == (if (architecture == "aarch64") 183 else 62)) { "Invalid WebView ELF architecture" }
            val offset = header.getLong(32); val stride = header.getShort(54).toInt() and 0xffff; val count = header.getShort(56).toInt() and 0xffff
            check(offset >= 0 && stride >= 56 && count in 1..1024) { "Invalid WebView ELF program headers" }
            var loads = 0
            repeat(count) { index ->
                val position = offset + index.toLong() * stride
                check(position >= offset) { "WebView ELF header overflow" }
                val program = read(position, 56)
                if (program.getInt(0) == 1) {
                    loads++
                    val alignment = program.getLong(48)
                    check(alignment > 0 && (alignment and (alignment - 1)) == 0L && (!android || alignment >= 16384) &&
                        program.getLong(8) % alignment == program.getLong(16) % alignment) { "Invalid WebView ELF segment alignment" }
                }
            }
            check(loads > 0) { "WebView ELF has no loadable segments" }
        }
    }
}
