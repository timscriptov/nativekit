import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import org.gradle.api.Project
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.tasks.Exec
import org.gradle.api.tasks.bundling.Zip
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile

/** Module-owned build/archive logic. Target code is inspected, never loaded by these tasks. */
object WebViewArtifacts {
    data class Target(val name: String, val machine: Int, val arch: String, val library: String, val source: String) {
        val android get() = name.startsWith("android")
        val linux get() = name.startsWith("linux")
        val windows get() = name == "mingwX64"
    }
    val targets = listOf(
        Target("androidNativeArm64", 183, "aarch64", "libnativekit_webview.so", "android/WebViewAndroid.cpp"),
        Target("androidNativeX64", 62, "x86_64", "libnativekit_webview.so", "android/WebViewAndroid.cpp"),
        Target("linuxX64", 62, "x86_64", "libnativekit_webview.so", "linux/WebViewGtk.cpp"),
        Target("linuxArm64", 183, "aarch64", "libnativekit_webview.so", "linux/WebViewGtk.cpp"),
        Target("mingwX64", 0x8664, "x86_64", "nativekit_webview.dll", "windows/WebViewWindows.cpp"),
    )
    const val maxBinary = 128 * 1024 * 1024
    fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun sorted(value: Any?): Any? = when (value) {
        is Map<*, *> -> value.entries.associate { it.key.toString() to sorted(it.value) }.toSortedMap()
        is Iterable<*> -> value.map(::sorted)
        else -> value
    }
    fun json(value: Any?): ByteArray = (JsonOutput.toJson(sorted(value)) + "\n").toByteArray(Charsets.UTF_8)
    @Suppress("UNCHECKED_CAST") fun parse(bytes: ByteArray): Map<String, Any?> {
        require(bytes.size <= 1024 * 1024) { "WebView metadata exceeds 1 MiB" }
        return JsonSlurper().parseText(bytes.toString(Charsets.UTF_8)) as? Map<String, Any?> ?: error("WebView metadata must be an object")
    }
    fun equal(left: Any?, right: Any?) = json(left).contentEquals(json(right))
    fun sources(module: File, target: Target): Map<String, ByteArray> {
        val paths = mutableListOf("ORIGIN.txt", "native/CMakeLists.txt", "native/exports.txt", "native/artifacts.gradle.kts",
            "src/nativeInterop/include/nativekit_webview.h", "native/${target.source}")
        if (target.linux) paths += listOf("native/linux/NativeKitGtkHost.cpp", "native/linux/nativekit_gtk_host.h")
        if (target.android) paths += "src/androidHost/java/com/mcal/nativekit/webview/NativeKitWebView.java"
        return paths.sorted().associateWith { module.resolve(it).readBytes() }
    }
    fun sourceHashes(module: File, target: Target) = sources(module, target).mapValues { sha(it.value) }
    fun exports(module: File, target: Target) = module.resolve("native/exports.txt").readLines()
        .filter { it.isNotBlank() && !it.startsWith("#") && (target.linux || it.startsWith("nk_webview_")) }.sorted()
    fun requirements(target: Target): List<String> = when {
        target.linux -> listOf("GTK >=3.24.25", "WebKitGTK 4.1 API >=2.40 and WebProcess/runtime resources", "wayland-client and a supported X11/Wayland display", "Target C++ runtime and transitive shared dependencies")
        target.android -> listOf("Android API >=26 and installed system WebView provider", "Packaged SDK NativeKitWebView Java host class", "Matching NDK C++ runtime if dynamically linked; external to this ZIP")
        else -> listOf("Windows x64 COM STA host and installed Microsoft Edge WebView2 Runtime", "Official WebView2Loader.dll if an import loader was selected", "Target C++ runtime DLLs if dynamically linked; external to this ZIP")
    }
    class Reader(val data: ByteArray) {
        val buffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        fun offset(value: Long): Int { require(value in 0..data.size.toLong()) { "Native offset outside file" }; return value.toInt() }
        fun bounds(at: Int, length: Int) { require(at >= 0 && length >= 0 && at <= data.size && length <= data.size - at) { "Native structure outside file" } }
        fun u16(at: Int): Int { bounds(at, 2); return buffer.getShort(at).toInt() and 65535 }
        fun u32(at: Int): Long { bounds(at, 4); return buffer.getInt(at).toLong() and 0xffffffffL }
        fun u64(at: Int): Long { bounds(at, 8); return buffer.getLong(at) }
        fun string(at: Int, end: Int = data.size): String {
            require(at >= 0 && at < end && end <= data.size) { "Invalid native string offset" }
            var last = at
            while (last < minOf(end, at + 65536) && data[last] != 0.toByte()) { require(data[last] >= 0) { "Non-ASCII native name" }; last++ }
            require(last < minOf(end, at + 65536)) { "Unterminated native string" }
            return data.copyOfRange(at, last).toString(Charsets.US_ASCII)
        }
    }
    fun inspect(data: ByteArray, target: Target, required: List<String>): Map<String, Any?> {
        require(data.isNotEmpty() && data.size <= maxBinary) { "Helper binary is empty or exceeds 128 MiB" }
        val r = Reader(data); val found = sortedSetOf<String>(); val dependencies = sortedSetOf<String>()
        val result = linkedMapOf<String, Any?>("architecture" to target.arch)
        if (!target.windows) {
            require(data.take(6) == listOf(127, 69, 76, 70, 2, 1).map { it.toByte() }) { "Expected little-endian ELF64 helper" }
            require(r.u16(16) == 3 && r.u16(18) == target.machine) { "ELF architecture/type mismatch" }
            val ph = r.u64(32); val sh = r.u64(40); val phSize = r.u16(54); val phCount = r.u16(56); val shSize = r.u16(58); val shCount = r.u16(60)
            require(phSize >= 56 && phCount in 1..1024 && shSize >= 64 && shCount > 0) { "Missing/invalid ELF headers" }
            val alignments = mutableListOf<Long>()
            repeat(phCount) { i ->
                val p = r.offset(ph + i.toLong() * phSize); r.bounds(p, 56)
                if (r.u32(p) == 1L) {
                    val align = r.u64(p + 48)
                    require(align > 0 && (align and (align - 1)) == 0L && r.u64(p + 8) % align == r.u64(p + 16) % align) { "Invalid ELF PT_LOAD alignment" }
                    alignments += align
                }
            }
            require(alignments.isNotEmpty()) { "No ELF PT_LOAD segments" }
            require(!target.android || alignments.min() >= 16384) { "Android PT_LOAD alignment below 16 KiB; rebuild with flexible-page-size flags" }
            val sections = List(shCount) { i -> r.offset(sh + i.toLong() * shSize).also { r.bounds(it, 64) } }
            for (s in sections) {
                val kind = r.u32(s + 4)
                if (kind != 6L && kind != 11L) continue
                val link = r.u32(s + 40); require(link < sections.size) { "Invalid ELF string table link" }
                val strings = sections[link.toInt()]; val stringStart = r.offset(r.u64(strings + 24)); val stringLength = r.offset(r.u64(strings + 32)); r.bounds(stringStart, stringLength)
                val start = r.offset(r.u64(s + 24)); val length = r.offset(r.u64(s + 32)); val stride = r.u64(s + 56)
                require(stride >= (if (kind == 11L) 24 else 16) && length.toLong() % stride == 0L && length / stride <= 65536) { "Invalid ELF symbol/dynamic table" }
                r.bounds(start, length)
                repeat((length / stride).toInt()) { i ->
                    val at = start + (i * stride).toInt()
                    if (kind == 11L) {
                        val name = r.u32(at); val info = data[at + 4].toInt() and 255; val visibility = data[at + 5].toInt() and 3
                        if (name != 0L && r.u16(at + 6) != 0 && (info shr 4) in listOf(1, 2) && (info and 15) in listOf(2, 10) && visibility in listOf(0, 3))
                            found += r.string(r.offset(stringStart + name), stringStart + stringLength)
                    } else if (r.u64(at) == 1L) dependencies += r.string(r.offset(stringStart + r.u64(at + 8)), stringStart + stringLength)
                }
            }
            result["format"] = "ELF64"; result["loadSegmentAlignments"] = alignments
        } else {
            require(data.size >= 64 && data[0] == 77.toByte() && data[1] == 90.toByte()) { "Expected PE32+ DLL" }
            val pe = r.offset(r.u32(0x3c)); r.bounds(pe, 24)
            require(r.u32(pe) == 0x4550L && r.u16(pe + 4) == target.machine && (r.u16(pe + 22) and 0x2000) != 0) { "PE architecture/type mismatch" }
            val count = r.u16(pe + 6); val optionalSize = r.u16(pe + 20); val optional = pe + 24
            require(r.u16(optional) == 0x20b && optionalSize >= 128 && count in 1..96 && r.u32(optional + 108) >= 2) { "Invalid PE32+ headers" }
            val sections = List(count) { i -> (optional + optionalSize + i * 40).also { r.bounds(it, 40) } }
            fun rva(value: Long, length: Int = 1): Int {
                for (s in sections) {
                    val address = r.u32(s + 12); val rawSize = r.u32(s + 16); val delta = value - address
                    if (delta >= 0 && delta < maxOf(rawSize, r.u32(s + 8))) {
                        require(delta + length <= rawSize) { "PE address points into uninitialized data" }
                        return r.offset(r.u32(s + 20) + delta).also { r.bounds(it, length) }
                    }
                }
                error("PE address is not in a section")
            }
            val exportRva = r.u32(optional + 112); val exportSize = r.u32(optional + 116)
            require(exportRva != 0L && exportSize >= 40) { "Helper DLL has no exports" }
            val directory = rva(exportRva, 40); val functions = r.u32(directory + 20); val names = r.u32(directory + 24)
            require(functions in 1L..100000L && names <= 100000) { "Invalid PE export counts" }
            val functionTable = rva(r.u32(directory + 28), functions.toInt() * 4); val nameTable = rva(r.u32(directory + 32), names.toInt() * 4); val ordinals = rva(r.u32(directory + 36), names.toInt() * 2)
            repeat(names.toInt()) { i ->
                val ordinal = r.u16(ordinals + i * 2); require(ordinal < functions) { "Invalid PE ordinal" }
                val address = r.u32(functionTable + ordinal * 4)
                if (address != 0L && address !in exportRva until exportRva + exportSize) {
                    rva(address)
                    if (sections.any { s -> address >= r.u32(s + 12) && address < r.u32(s + 12) + r.u32(s + 16) && (r.u32(s + 36) and 0x20000000L) != 0L })
                        found += r.string(rva(r.u32(nameTable + i * 4)))
                }
            }
            val imports = r.u32(optional + 120); val importSize = r.u32(optional + 124)
            if (imports != 0L) {
                require(importSize >= 20) { "Invalid PE import table" }; var ended = false
                for (i in 0 until minOf(importSize / 20, 4096).toInt()) {
                    val at = rva(imports + i * 20L, 20)
                    if ((0..4).all { r.u32(at + it * 4) == 0L }) { ended = true; break }
                    dependencies += r.string(rva(r.u32(at + 12)))
                }
                require(ended) { "Unterminated PE import table" }
            }
            result["format"] = "PE32+"
        }
        require(found.containsAll(required)) { "Helper is missing defined ABI function exports: ${(required - found).joinToString()}" }
        result["exports"] = found.toList(); result["nativeDependencies"] = dependencies.toList()
        return result
    }
    fun library(stage: File, target: Target) = stage.resolve("${if (target.windows) "bin" else "lib"}/${target.library}")
    fun file(path: String?, label: String, directory: Boolean = false): File {
        require(path != null) { "$label is required; see webview/native/PACKAGING.md" }
        return File(path).canonicalFile.also { require(if (directory) it.isDirectory else it.isFile) { "$label does not exist: $it" } }
    }
    data class Configuration(val command: List<String>, val environment: Map<String, String>)
    fun configure(project: Project, target: Target, output: File, cmake: String, generator: String): Configuration {
        fun property(key: String) = project.providers.gradleProperty(key).orNull
        fun installed(path: String?, label: String, directory: Boolean = false) = file(path?.let { project.file(it).path }, label, directory)
        val prefix = "nativekit.webview.${target.name}"
        val stage = output.resolve("stage").apply { mkdirs() }; stage.resolve("build-info.json").delete()
        val info = linkedMapOf<String, Any?>("formatVersion" to 1, "target" to target.name, "sourceSha256" to sourceHashes(project.projectDir, target))
        val args = mutableListOf(cmake, "-S", project.file("native").absolutePath, "-B", output.resolve("cmake").absolutePath, "-G", generator,
            "-DCMAKE_BUILD_TYPE=Release", "-DCMAKE_INSTALL_PREFIX=${stage.absolutePath}", "-DNATIVEKIT_WEBVIEW_TESTS=OFF")
        val environment = mutableMapOf<String, String>()
        val toolchain = property("$prefix.toolchain")?.let { installed(it, "Target CMake toolchain") }
        val sysroot = property("$prefix.sysroot")?.let { installed(it, "Target sysroot", true) }
        if (toolchain != null) { args += "-DCMAKE_TOOLCHAIN_FILE=${toolchain.absolutePath}"; info["toolchainSha256"] = sha(toolchain.readBytes()) }
        if (sysroot != null) args += "-DCMAKE_SYSROOT=${sysroot.absolutePath}"
        when {
            target.android -> {
                require(toolchain == null) { "Android uses the NDK toolchain; omit $prefix.toolchain" }
                val ndk = installed(property("nativekit.webview.ndk") ?: project.providers.environmentVariable("ANDROID_NDK_HOME").orNull, "Installed NDK r27+ root", true)
                val revision = Regex("Pkg.Revision\\s*=\\s*([^\\r\\n]+)").find(ndk.resolve("source.properties").readText())?.groupValues?.get(1)?.trim()
                require(revision != null && revision.substringBefore('.').toInt() >= 27) { "NDK r27+ is required for 16 KiB flexible page sizes" }
                val api = property("nativekit.webview.androidApi")?.toInt() ?: 26; require(api >= 26) { "Android minimum API must be >=26" }
                val ndkToolchain = installed(ndk.resolve("build/cmake/android.toolchain.cmake").path, "NDK toolchain")
                args += listOf("-DCMAKE_TOOLCHAIN_FILE=$ndkToolchain", "-DANDROID_ABI=${if (target.arch == "aarch64") "arm64-v8a" else "x86_64"}", "-DANDROID_PLATFORM=android-$api", "-DANDROID_STL=c++_shared", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
                info["ndkRevision"] = revision; info["androidMinimumApi"] = api
            }
            target.linux -> {
                val machine = System.getProperty("os.arch").lowercase(Locale.ROOT)
                val cross = !System.getProperty("os.name").startsWith("Linux") || (if (target.arch == "aarch64") machine !in listOf("aarch64", "arm64") else machine !in listOf("x86_64", "amd64"))
                val pc = property("$prefix.pkgConfigLibdir")
                require(!cross || toolchain != null && sysroot != null && pc != null) { "Cross Linux helper requires $prefix.toolchain, .sysroot and .pkgConfigLibdir for target GTK/WebKit/Wayland" }
                if (pc != null) {
                    val entries = pc.split(File.pathSeparator).map { installed(it, "Target pkg-config directory", true).absolutePath }
                    environment["PKG_CONFIG_LIBDIR"] = entries.joinToString(File.pathSeparator); environment["PKG_CONFIG_PATH"] = ""
                }
                if (sysroot != null) environment["PKG_CONFIG_SYSROOT_DIR"] = sysroot.absolutePath
                info["linuxCrossCompilation"] = cross
            }
            else -> {
                require(toolchain != null) { "Windows requires an explicit Clang-MinGW $prefix.toolchain" }
                require(System.getProperty("os.name").startsWith("Windows") || sysroot != null) { "Cross Windows helper requires an actual MinGW $prefix.sysroot" }
                val include = installed(property("nativekit.webview.webview2Include"), "Official WebView2 include directory", true)
                val header = installed(include.resolve("WebView2.h").path, "Official WebView2.h")
                val loader = installed(property("nativekit.webview.webview2Loader"), "Compatible official WebView2Loader library")
                val license = installed(property("nativekit.webview.webview2License"), "Official WebView2 redistributable license/notice")
                require(license.length() in 1..1048576) { "WebView2 notice is empty or oversized" }
                args += listOf("-DWEBVIEW2_INCLUDE_DIR=$include", "-DWEBVIEW2_LOADER_LIBRARY=$loader")
                info["webView2Inputs"] = mapOf("headerSha256" to sha(header.readBytes()), "loaderSha256" to sha(loader.readBytes()), "licenseSha256" to sha(license.readBytes()))
                stage.resolve("notices").mkdirs(); license.copyTo(stage.resolve("notices/WEBVIEW2-LICENSE.txt"), overwrite = true)
            }
        }
        stage.resolve("configure-info.json").writeBytes(json(info))
        return Configuration(args, environment)
    }
    fun finishBuild(module: File, target: Target, stage: File) {
        val info = parse(stage.resolve("configure-info.json").readBytes()).toMutableMap()
        require(equal(info["sourceSha256"], sourceHashes(module, target))) { "Helper sources changed during native build; rebuild" }
        val library = library(stage, target); require(library.isFile && library.length() in 1..maxBinary.toLong()) { "CMake did not install the expected shared helper: $library" }
        val data = library.readBytes(); info["librarySha256"] = sha(data); info["binaryInspection"] = inspect(data, target, exports(module, target))
        stage.resolve("build-info.json").writeBytes(json(info))
    }
    fun entries(module: File, target: Target, info: Map<String, Any?>, data: ByteArray, vendor: ByteArray?): MutableMap<String, ByteArray> {
        require(info["target"] == target.name && (info["formatVersion"] as? Number)?.toInt() == 1) { "Wrong helper metadata target/format" }
        require(equal(info["sourceSha256"], sourceHashes(module, target))) { "Helper sources changed since build; rebuild the target helper" }
        require(info["librarySha256"] == sha(data)) { "Helper binary differs from completed build" }
        val required = exports(module, target); val inspection = inspect(data, target, required)
        require(equal(info["binaryInspection"], inspection)) { "Helper inspection metadata differs from binary" }
        if (target.android) require((info["androidMinimumApi"] as? Number)?.toInt()?.let { it >= 26 } == true && info["ndkRevision"] is String) { "Android NDK/minimum API provenance missing" }
        val abi = mapOf("webview" to 1, "gtkHost" to if (target.linux) 1 else null, "pointerBits" to 64, "requiredExports" to required)
        val result = linkedMapOf("lib/${target.library}" to data, "metadata/abi.json" to json(abi), "metadata/build-info.json" to json(info),
            "metadata/exports.txt" to (required.joinToString("\n") + "\n").toByteArray(), "notices/NativeKit-LICENSE.txt" to module.parentFile.resolve("LICENSE").readBytes(),
            "notices/NativeKit-ORIGIN.txt" to module.resolve("ORIGIN.txt").readBytes(),
            "notices/EXTERNAL-DEPENDENCIES.txt" to ("Only the SDK helper native binary is bundled. External requirements:\n" + requirements(target).joinToString("\n") { "- $it" } + "\nStatic WebView2 loader code, if selected, is covered by the supplied vendor notice.\n").toByteArray())
        sources(module, target).forEach { (name, bytes) -> result["metadata/source/$name"] = bytes }
        if (target.windows) {
            val inputs = info["webView2Inputs"] as? Map<*, *> ?: error("Official WebView2 input provenance missing")
            require(vendor != null && vendor.size in 1..1048576 && inputs["licenseSha256"] == sha(vendor) && listOf("headerSha256", "loaderSha256").all { (inputs[it] as? String)?.length == 64 }) { "Official WebView2 license/header/loader provenance mismatch" }
            result["notices/WEBVIEW2-LICENSE.txt"] = vendor
        }
        return result
    }
    fun manifest(target: Target, version: String, entries: Map<String, ByteArray>): Map<String, Any?> {
        require(version.isNotEmpty() && version.length <= 200 && version.none { it in "/\\\u0000" }) { "Invalid SDK version" }
        return mapOf("formatVersion" to 1, "artifactId" to "runtime-webview-${target.name.lowercase(Locale.ROOT)}", "version" to version, "target" to target.name,
            "abi" to parse(entries.getValue("metadata/abi.json")), "binary" to parse(entries.getValue("metadata/build-info.json"))["binaryInspection"],
            "bundledNativeFiles" to listOf("lib/${target.library}"), "externalRequirements" to requirements(target),
            "entries" to entries.mapValues { mapOf("sha256" to sha(it.value), "size" to it.value.size) })
    }
    fun readArchive(archive: File): MutableMap<String, ByteArray> {
        require(archive.isFile && archive.length() <= 192L * 1024 * 1024) { "Archive missing or exceeds 192 MiB" }
        val result = linkedMapOf<String, ByteArray>(); var total = 0L; var count = 0
        ZipFile(archive).use { zip ->
            zip.entries().asSequence().forEach { item ->
                count++; require(count <= 256 && item.name.length <= 1024 && !item.name.startsWith('/') && '\\' !in item.name && item.name.split('/').none { it == ".." || ':' in it }) { "Unsafe/excessive archive entry" }
                if (!item.isDirectory) {
                    require(item.size in 0..maxBinary.toLong() && item.name !in result) { "Duplicate/oversized archive entry" }
                    total += item.size; require(total <= 192L * 1024 * 1024) { "Archive expanded-size budget exceeded" }
                    val bytes = zip.getInputStream(item).use { it.readNBytes(item.size.toInt() + 1) }
                    require(bytes.size.toLong() == item.size) { "Archive entry length mismatch" }; result[item.name] = bytes
                }
            }
        }
        return result
    }
    fun validate(module: File, target: Target, version: String, archive: File): MutableMap<String, ByteArray> {
        val entries = readArchive(archive); val manifestBytes = entries.remove("metadata/manifest.json") ?: error("Helper manifest missing")
        val info = parse(entries.getValue("metadata/build-info.json"))
        val expected = WebViewArtifacts.entries(module, target, info, entries.getValue("lib/${target.library}"), entries["notices/WEBVIEW2-LICENSE.txt"])
        require(entries.keys == expected.keys && entries.all { (name, bytes) -> bytes.contentEquals(expected.getValue(name)) }) { "Archive source/header/export/license/payload entries differ from current module" }
        require(manifestBytes.contentEquals(json(manifest(target, version, expected)))) { "Manifest ABI/target/version/hash mismatch" }
        entries["metadata/manifest.json"] = manifestBytes; return entries
    }
    fun stage(project: Project, target: Target, version: String, nativeStage: File, prepared: File, local: File?) {
        val files = if (local != null) validate(project.projectDir, target, version, local) else {
            val infoFile = nativeStage.resolve("build-info.json"); require(infoFile.isFile) { "No completed helper build marker; run buildWebViewHelper${target.name}" }
            val info = parse(infoFile.readBytes()); val file = library(nativeStage, target)
            require(file.isFile && file.length() in 1..maxBinary.toLong()) { "Expected target shared library missing" }
            entries(project.projectDir, target, info, file.readBytes(), if (target.windows) nativeStage.resolve("notices/WEBVIEW2-LICENSE.txt").readBytes() else null).also {
                it["metadata/manifest.json"] = json(manifest(target, version, it))
            }
        }
        project.delete(prepared); prepared.mkdirs()
        files.forEach { (name, bytes) -> prepared.resolve(name).also { it.parentFile.mkdirs() }.writeBytes(bytes) }
    }
    /** Synthetic parser/archive inputs only; these bytes are never executable backends. */
    fun elfFixture(names: List<String>, machine: Int = 62, alignment: Long = 16384): ByteArray {
        val strings = java.io.ByteArrayOutputStream().apply { write(0) }; val offsets = linkedMapOf<String, Int>()
        (names + "libfixture-external.so").forEach { offsets[it] = strings.size(); strings.write(it.toByteArray()); strings.write(0) }
        val stringBytes = strings.toByteArray(); val symbolStart = (384 + stringBytes.size + 7) and -8
        val dynamicStart = symbolStart + (names.size + 1) * 24; val data = ByteArray(dynamicStart + 32); val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        byteArrayOf(127, 69, 76, 70, 2, 1, 1).copyInto(data)
        b.putShort(16, 3); b.putShort(18, machine.toShort()); b.putInt(20, 1); b.putLong(32, 64); b.putLong(40, 128)
        b.putShort(52, 64); b.putShort(54, 56); b.putShort(56, 1); b.putShort(58, 64); b.putShort(60, 4)
        b.putInt(64, 1); b.putInt(68, 5); b.putLong(96, data.size.toLong()); b.putLong(104, data.size.toLong()); b.putLong(112, alignment)
        fun section(at: Int, kind: Int, offset: Int, size: Int, link: Int, stride: Int) {
            b.putInt(at + 4, kind); b.putLong(at + 24, offset.toLong()); b.putLong(at + 32, size.toLong()); b.putInt(at + 40, link); b.putLong(at + 56, stride.toLong())
        }
        section(192, 3, 384, stringBytes.size, 0, 0); section(256, 11, symbolStart, (names.size + 1) * 24, 1, 24); section(320, 6, dynamicStart, 32, 1, 16)
        stringBytes.copyInto(data, 384)
        names.forEachIndexed { index, name -> val at = symbolStart + (index + 1) * 24; b.putInt(at, offsets.getValue(name)); data[at + 4] = 0x12; b.putShort(at + 6, 1); b.putLong(at + 8, 4096L + index * 8) }
        b.putLong(dynamicStart, 1); b.putLong(dynamicStart + 8, offsets.getValue("libfixture-external.so").toLong()); return data
    }
    fun peFixture(names: List<String>, machine: Int = 0x8664): ByteArray {
        val data = ByteArray(16384); val b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        data[0] = 77; data[1] = 90; b.putInt(0x3c, 0x80); b.putInt(0x80, 0x4550); b.putShort(0x84, machine.toShort()); b.putShort(0x86, 1); b.putShort(0x94, 240); b.putShort(0x96, 0x2002)
        val optional = 0x98; b.putShort(optional, 0x20b); b.putInt(optional + 108, 16); b.putInt(optional + 112, 4096); b.putInt(optional + 116, 256)
        val section = optional + 240; b.putInt(section + 8, data.size - 512); b.putInt(section + 12, 4096); b.putInt(section + 16, data.size - 512); b.putInt(section + 20, 512); b.putInt(section + 36, 0x60000020)
        fun rva(raw: Int) = raw - 512 + 4096
        b.putInt(512 + 20, names.size); b.putInt(512 + 24, names.size); b.putInt(512 + 28, rva(0x600)); b.putInt(512 + 32, rva(0x300)); b.putInt(512 + 36, rva(0x700))
        var text = 0x800
        names.forEachIndexed { index, name ->
            b.putInt(0x300 + index * 4, rva(text)); b.putInt(0x600 + index * 4, rva(0x2000 + index * 8)); b.putShort(0x700 + index * 2, index.toShort())
            val bytes = (name + "\u0000").toByteArray(); bytes.copyInto(data, text); text += bytes.size
        }
        return data
    }
    fun inputFixtures(module: File, temporary: File) {
        fun fails(label: String, block: () -> Unit) { var failed = false; try { block() } catch (_: IllegalArgumentException) { failed = true }; check(failed) { "Expected artifact rejection: $label" } }
        val android = targets.first(); val names = exports(module, android)
        inspect(elfFixture(names, 183), android, names)
        fails("16 KiB") { inspect(elfFixture(names, 183, 4096), android, names) }
        fails("architecture") { inspect(elfFixture(names, 62), android, names) }
        fails("missing export") { inspect(elfFixture(names.dropLast(1), 183), android, names) }
        fails("truncated binary") { inspect(byteArrayOf(0), android, names) }
        val windows = targets.last(); val winNames = exports(module, windows); val pe = peFixture(winNames)
        inspect(pe, windows, winNames)
        fails("PE architecture") { inspect(peFixture(winNames, 0x14c), windows, winNames) }
        val forwarded = pe.copyOf(); ByteBuffer.wrap(forwarded).order(ByteOrder.LITTLE_ENDIAN).putInt(0x600, 0x1050)
        fails("forwarded export") { inspect(forwarded, windows, winNames) }
        val linux = targets.first { it.name == "linuxX64" }; val copy = temporary.resolve("webview"); val bytes = elfFixture(exports(module, linux))
        sources(module, linux).forEach { (name, data) -> copy.resolve(name).also { it.parentFile.mkdirs() }.writeBytes(data) }
        temporary.resolve("LICENSE").writeBytes(module.parentFile.resolve("LICENSE").readBytes())
        val info = mapOf("formatVersion" to 1, "target" to linux.name, "sourceSha256" to sourceHashes(copy, linux), "librarySha256" to sha(bytes), "binaryInspection" to inspect(bytes, linux, exports(copy, linux)))
        val content = entries(copy, linux, info, bytes, null); content["metadata/manifest.json"] = json(manifest(linux, "fixture", content))
        fun zip(file: File) { java.util.zip.ZipOutputStream(file.outputStream()).use { output -> content.toSortedMap().forEach { (name, value) -> val entry = java.util.zip.ZipEntry(name); entry.setTimeLocal(java.time.LocalDateTime.of(1980, 1, 1, 0, 0)); output.putNextEntry(entry); output.write(value); output.closeEntry() } } }
        val first = temporary.resolve("first.zip"); val second = temporary.resolve("second.zip"); zip(first); zip(second)
        check(first.readBytes().contentEquals(second.readBytes())); validate(copy, linux, "fixture", first)
        fails("SDK version") { validate(copy, linux, "wrong-version", first) }
        content["notices/NativeKit-LICENSE.txt"] = byteArrayOf(1); zip(second)
        fails("notice tampering") { validate(copy, linux, "fixture", second) }
        copy.resolve("ORIGIN.txt").appendText("source drift")
        fails("source drift") { validate(copy, linux, "fixture", first) }
    }

}

val cmake = providers.gradleProperty("nativekit.webview.cmake").orElse("cmake")
val generator = providers.gradleProperty("nativekit.webview.generator").orElse("Ninja")
WebViewArtifacts.targets.forEach { target ->
    val suffix = target.name.replaceFirstChar { it.uppercaseChar() }
    val lower = target.name.lowercase(Locale.ROOT)
    val output = layout.buildDirectory.dir("webview-helper/${target.name}")
    val nativeStage = output.map { it.dir("stage") }
    val prepared = output.map { it.dir("archive") }
    val local = providers.gradleProperty("nativekit.webview.${target.name}.archive").orNull?.let { project.file(it) }
    val configure = tasks.register<Exec>("configureWebViewHelper$suffix") {
        group = "webview native artifacts"
        doFirst { val config = WebViewArtifacts.configure(project, target, output.get().asFile, cmake.get(), generator.get()); commandLine(config.command); environment(config.environment) }
    }
    val compile = tasks.register<Exec>("compileWebViewHelper$suffix") {
        group = "webview native artifacts"; dependsOn(configure)
        doFirst {
            val parallel = providers.gradleProperty("nativekit.webview.parallel").orElse("2").get().toInt(); require(parallel in 1..32)
            commandLine(cmake.get(), "--build", output.get().dir("cmake").asFile.absolutePath, "--config", "Release", "--parallel", parallel.toString())
        }
    }
    val install = tasks.register<Exec>("installWebViewHelper$suffix") {
        group = "webview native artifacts"; dependsOn(compile)
        doFirst { commandLine(cmake.get(), "--install", output.get().dir("cmake").asFile.absolutePath, "--config", "Release") }
    }
    val build = tasks.register("buildWebViewHelper$suffix") {
        group = "webview native artifacts"; description = "Build and ABI-inspect the real ${target.name} shared helper using installed target dependencies."
        dependsOn(install)
        doLast { WebViewArtifacts.finishBuild(projectDir, target, nativeStage.get().asFile) }
    }
    val prepare = tasks.register("prepareWebViewHelper${suffix}Archive") {
        group = "webview native artifacts"; if (local == null) dependsOn(build)
        doLast { WebViewArtifacts.stage(project, target, version.toString(), nativeStage.get().asFile, prepared.get().asFile, local) }
    }
    val archive = tasks.register<Zip>("packageWebViewHelper$suffix") {
        group = "webview native artifacts"; description = "Create the deterministic validated ${target.name} helper ZIP."
        dependsOn(prepare); from(prepared)
        archiveFileName.set("runtime-webview-$lower-${project.version}.zip")
        destinationDirectory.set(layout.buildDirectory.dir("distributions"))
        isPreserveFileTimestamps = false; isReproducibleFileOrder = true; includeEmptyDirs = false
        filePermissions { unix("rw-r--r--") }; dirPermissions { unix("rwxr-xr-x") }
        doLast { WebViewArtifacts.validate(projectDir, target, version.toString(), archiveFile.get().asFile) }
    }
    val validate = tasks.register("validateWebViewHelper${suffix}Archive") {
        group = "verification"; dependsOn(archive)
        doLast { WebViewArtifacts.validate(projectDir, target, version.toString(), archive.get().archiveFile.get().asFile) }
    }
    extensions.getByType<PublishingExtension>().publications.create<MavenPublication>("webviewHelper$suffix") {
        artifactId = "runtime-webview-$lower"
        artifact(archive.flatMap { it.archiveFile }) { extension = "zip"; builtBy(validate) }
        pom { description.set("Optional NativeKit ${target.name} shared WebView helper; external engine dependencies are declared in archive metadata.") }
    }
}

// Pure source/byte fixtures: no native compiler, binary download, target execution, or engine required.
tasks.register("checkWebViewArtifactInputFixtures") {
    group = "verification"
    doLast { WebViewArtifacts.inputFixtures(projectDir, temporaryDir) }
}
