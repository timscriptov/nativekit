package com.mcal.nativekit.gradle

import groovy.json.JsonSlurper
import org.gradle.api.*
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.file.*
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import java.io.File
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipFile
import java.util.concurrent.TimeUnit

internal const val MAC_RUNTIME_INSTALL_NAME = "@rpath/libnativekit_runtime.dylib"
private val macRuntimeRequiredExports = setOf("_nk_runtime_lookup", "_nk_runtime_abi_version")

/** K/N invokes Apple's ld directly. Each argument stays separate, including paths with commas/spaces. */
internal fun macRuntimeCompilerArguments(runtime: File): List<String> {
    require(runtime.isAbsolute) { "The staged NativeKit macOS runtime path must be absolute" }
    return (listOf("-needed_library", runtime.absolutePath) +
        macRuntimeRequiredExports.flatMap { listOf("-u", it) })
        .flatMap { listOf("-linker-option", it) }
}

/** Accept thin and universal otool output, requiring the relocatable install name in every slice. */
internal fun validateMacRuntimeInstallNames(output: String) {
    var awaitingName = false
    var names = 0
    for (line in output.lineSequence().map(String::trim).filter(String::isNotEmpty)) {
        if (line.endsWith(":")) {
            check(!awaitingName) { "NativeKit macOS runtime has no LC_ID_DYLIB" }
            awaitingName = true
        } else {
            check(awaitingName && line == MAC_RUNTIME_INSTALL_NAME) {
                "NativeKit macOS runtime must have LC_ID_DYLIB $MAC_RUNTIME_INSTALL_NAME; rebuild the matching SDK runtime"
            }
            awaitingName = false
            names++
        }
    }
    check(names > 0 && !awaitingName) { "NativeKit macOS runtime has no LC_ID_DYLIB" }
}

internal fun validateMacRuntimeExports(output: String) {
    val exports = output.lineSequence().map(String::trim).toSet()
    check(exports.containsAll(macRuntimeRequiredExports)) {
        "NativeKit macOS runtime is missing required Root ABI exports: ${macRuntimeRequiredExports - exports}"
    }
}

@CacheableTask
public abstract class GenerateDesktopLauncher : DefaultTask() {
    @get:Input public abstract val applicationFactory: Property<String>
    @get:Input public abstract val applicationId: Property<String>
    @get:Input public abstract val label: Property<String>
    @get:Input public abstract val width: Property<Int>
    @get:Input public abstract val height: Property<Int>
    @get:Input public abstract val backend: Property<String>
    @get:Input public abstract val software: Property<Boolean>
    @get:Input public abstract val host: Property<String>
    @get:Input public abstract val linuxHost: Property<String>
    @get:Input public abstract val webView: Property<Boolean>
    @get:OutputDirectory public abstract val directory: DirectoryProperty
    init { host.convention("linux"); linuxHost.convention("sdl"); webView.convention(false); applicationId.convention("com.example.nativekit") }
    @TaskAction public fun generate() {
        val factory = applicationFactory.get()
        val id = validatedLauncherId(applicationId.get())
        validateAppleFactory(factory)
        require(width.get() in 1..8192 && height.get() in 1..8192) { "Window dimensions must be in 1..8192" }
        require(host.get() in setOf("linux", "windows", "macos")) { "Unsupported NativeKit desktop host" }
        val windows = host.get() == "windows"
        val macos = host.get() == "macos"
        require(linuxHost.get() in setOf("sdl", "gtk", "auto")) { "nativekit.linuxHost must be sdl, gtk or auto" }
        require(windows || macos || !webView.get() || linuxHost.get() != "sdl") { "Linux WebView requires nativekit.linuxHost=gtk or auto" }
        if (macos) { require(label.get().isNotBlank() && label.get().length <= 256); appleXml(label.get()) }
        val backends = if (windows) setOf("Auto", "DirectX12", "Vulkan", "OpenGL") else if (macos) setOf("Auto", "Metal", "OpenGL") else setOf("Auto", "Vulkan", "OpenGL")
        require(backend.get() in backends) { "Unsupported ${host.get()} backend: ${backend.get()}" }
        val title = buildString {
            for (char in label.get()) when (char) {
                '\\', '"', '$' -> { append('\\'); append(char) }
                in '\u0000'..'\u001f', '\u007f' -> append("\\u%04x".format(char.code))
                else -> append(char)
            }
        }
        val entry = if (windows) "com.mcal.platform.windows.NativeKitWindows" else if (macos) "com.mcal.platform.macos.NativeKitMacOS" else "com.mcal.platform.linux.NativeKitLinux"
        val options = if (windows) "com.mcal.platform.windows.WindowsWindowOptions" else if (macos) "com.mcal.platform.macos.MacOSWindowOptions" else "com.mcal.platform.linux.LinuxWindowOptions"
        val linuxSelection = if (windows || macos) "" else ", hostBackend = com.mcal.platform.linux.LinuxHostBackend." +
            when (linuxHost.get()) { "gtk" -> "GTK"; "auto" -> "Auto"; else -> "SDL" }
        File(directory.get().asFile, "NativeKitDesktopEntry.kt").apply {
            parentFile.mkdirs()
            writeText("""
                package com.mcal.nativekit.launcher
                import com.mcal.platform.withIdentity
                fun main() {
                    $entry.run($factory().withIdentity(com.mcal.platform.ApplicationIdentity("$id", "public")), $options(
                        title = "$title", width = ${width.get()}, height = ${height.get()},
                        backend = com.mcal.rhi.WgpuBackend.${backend.get()}, software = ${software.get()}$linuxSelection,
                    ))
                }
            """.trimIndent() + "\n")
        }
    }
}

private const val DESKTOP_ENTRY_LIMIT = 32L * 1024 * 1024
private const val WINDOWS_ROOT_LIMIT = 64L * 1024 * 1024
private const val DESKTOP_TOTAL_LIMIT = 128L * 1024 * 1024
private fun desktopEntryLimit(windowsRuntimeRoot: Boolean): Long =
    if (windowsRuntimeRoot) WINDOWS_ROOT_LIMIT else DESKTOP_ENTRY_LIMIT

/** Hash and optionally stage without retaining an entire archive entry in memory. */
private fun streamDesktopEntry(zip: ZipFile, entry: java.util.zip.ZipEntry, limit: Long, remaining: Long, destination: File? = null): Pair<Long, String> {
    check(remaining >= 0) { "NativeKit resources exceed their byte budget" }
    val digest = MessageDigest.getInstance("SHA-256")
    var count = 0L
    val output = destination?.outputStream() ?: java.io.OutputStream.nullOutputStream()
    output.use { sink ->
        zip.getInputStream(entry).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                count += read
                check(count <= limit && count <= remaining) { "NativeKit resources exceed their byte budget" }
                digest.update(buffer, 0, read)
                sink.write(buffer, 0, read)
            }
        }
    }
    return count to digest.digest().joinToString("") { "%02x".format(it) }
}

/** Read producer evidence before staging any Windows runtime DLL. The archive itself
 * is already SHA-pinned by the caller; this validates its internal closure. */
private fun windowsRuntimeEvidence(zip: ZipFile): Map<String, String> {
    val entries = linkedMapOf<String, java.util.zip.ZipEntry>()
    val seen = mutableSetOf<String>()
    zip.entries().asSequence().forEach { entry ->
        val name = if (entry.isDirectory) entry.name.removeSuffix("/") else entry.name
        check(name.isNotEmpty() && !name.startsWith('/') && !name.contains('\\') && !name.contains(':') &&
            name.none { it.code < 32 || it.code == 127 } && name.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Invalid Windows runtime archive path" }
        val key = name.lowercase(Locale.ROOT)
        check(seen.size < 8192 && seen.add(key)) { "Duplicate Windows runtime archive path" }
        if (!entry.isDirectory) entries[key] = entry
    }
    val dlls = entries.keys.filter { it.endsWith(".dll") }.toSet()
    check(dlls.all { it.startsWith("lib/") && it.removePrefix("lib/").matches(Regex("[a-z0-9_+.-]+\\.dll")) && !it.contains("..") }) { "Invalid Windows runtime DLL path" }
    val extra = dlls - "lib/nativekit_runtime.dll"
    fun bytes(entry: java.util.zip.ZipEntry, limit: Int): ByteArray = zip.getInputStream(entry).use {
        it.readNBytes(limit + 1).also { content -> check(content.size <= limit) { "NativeKit resources exceed their byte budget" } }
    }
    fun json(key: String): Map<*, *>? {
        val entry = entries[key] ?: return null
        return JsonSlurper().parseText(bytes(entry, 4 * 1024 * 1024).toString(Charsets.UTF_8)) as? Map<*, *>
            ?: error("Invalid Windows runtime metadata")
    }
    val validation = json("licenses/validation.json")
    val declared = validation?.get("windowsDependencyClosure")
    // Published legacy pinned archives predate closure evidence and carry only Root.
    if (declared == null && extra.isEmpty()) return emptyMap()
    val closure = declared as? List<*> ?: error("Missing Windows runtime dependency closure")
    check(closure.size <= 64) { "Windows runtime dependency closure exceeds its bound" }
    val hashes = linkedMapOf<String, String>()
    closure.forEach { raw ->
        val item = raw as? Map<*, *> ?: error("Invalid Windows runtime dependency")
        val name = item["name"] as? String ?: error("Missing Windows runtime dependency name")
        val digest = item["sha256"] as? String ?: error("Missing Windows runtime dependency hash")
        check(name == name.lowercase(Locale.ROOT) && name.matches(Regex("[a-z0-9_+.-]{1,128}\\.dll")) && !name.contains("..") &&
            name != "nativekit_runtime.dll" && digest.matches(Regex("[0-9a-f]{64}")) && item["imports"] is List<*> && hashes.putIfAbsent("lib/$name", digest) == null) {
            "Invalid or duplicate Windows runtime dependency"
        }
    }
    check(hashes.keys == extra) { "Windows runtime archive DLLs differ from validated closure" }
    val packageMetadata = json("licenses/package.json") ?: error("Missing Windows runtime package inventory")
    check(packageMetadata["target"] == "mingwX64") { "Windows runtime package target mismatch" }
    val inventory = packageMetadata["files"] as? Map<*, *> ?: error("Missing Windows runtime package inventory")
    check(inventory.size in 1..8192) { "Invalid Windows runtime package inventory" }
    val listed = linkedMapOf<String, String>()
    inventory.forEach { (rawPath, rawHash) ->
        check(rawPath is String && rawHash is String && rawHash.matches(Regex("[0-9a-f]{64}"))) { "Invalid Windows runtime package hash" }
        val key = rawPath.lowercase(Locale.ROOT)
        check(key != "licenses/package.json" && listed.putIfAbsent(key, rawHash) == null && entries[key]?.name == rawPath) { "Invalid or duplicate Windows runtime package entry" }
    }
    check(listed.keys == entries.keys - "licenses/package.json") { "Windows runtime package inventory does not match archive" }
    check(hashes.all { (path, digest) -> listed[path] == digest } && listed.containsKey("lib/nativekit_runtime.dll") && listed.containsKey("licenses/validation.json")) { "Windows runtime hashes differ from closure" }
    if (hashes.isNotEmpty()) {
        val proof = json("licenses/mingw/provenance.json") ?: error("Missing MinGW runtime notice provenance")
        val proofDlls = proof["dlls"] as? Map<*, *> ?: error("Missing MinGW notice DLL hashes")
        check(hashes.all { (path, digest) -> proofDlls[path.removePrefix("lib/")] == digest }) { "MinGW notice evidence does not match closure" }
        val proofFiles = proof["files"] as? Map<*, *> ?: error("Missing MinGW notice files")
        check(proofFiles.isNotEmpty() && proofFiles.size <= 128) { "Invalid MinGW notice files" }
        proofFiles.forEach { (rawPath, rawHash) ->
            check(rawPath is String && rawHash is String && rawPath.isNotEmpty() && !rawPath.startsWith('/') &&
                !rawPath.contains('\\') && !rawPath.contains(':') && rawPath.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
                listed["licenses/mingw/$rawPath".lowercase(Locale.ROOT)] == rawHash) { "Invalid MinGW notice evidence" }
        }
        for (key in listOf("licenseFiles", "runtimeExceptionFiles", "attributionFiles")) {
            val names = proof[key] as? List<*> ?: error("Missing MinGW notice category")
            check(names.isNotEmpty() && names.all { it is String && proofFiles.containsKey(it) }) { "Invalid MinGW notice category" }
        }
    }
    var total = 0L
    listed.forEach { (path, expected) ->
        val entry = checkNotNull(entries[path])
        val (size, actual) = streamDesktopEntry(zip, entry,
            desktopEntryLimit(entry.name == "lib/nativekit_runtime.dll"), DESKTOP_TOTAL_LIMIT - total)
        total += size
        check(actual == expected) { "Windows runtime package entry hash mismatch" }
    }
    return listed
}

/** Publishes a complete install directory only after validating every input archive. */
@CacheableTask
public abstract class PrepareDesktopResources : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) public abstract val runtime: RegularFileProperty
    @get:Input public abstract val sha256: Property<String>
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) public abstract val fonts: RegularFileProperty
    @get:Input public abstract val host: Property<String>
    @get:InputFile @get:Optional @get:PathSensitive(PathSensitivity.NONE) public abstract val sdl: RegularFileProperty
    @get:Input @get:Optional public abstract val sdlSha256: Property<String>
    @get:OutputDirectory public abstract val directory: DirectoryProperty
    init { host.convention("linux") }
    private fun verify(file: File, expected: String) {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val block = ByteArray(64 * 1024)
            while (true) { val n = input.read(block); if (n < 0) break; hash.update(block, 0, n) }
        }
        check(hash.digest().joinToString("") { "%02x".format(it) } == expected) { "NativeKit runtime checksum mismatch" }
    }
    @TaskAction public fun unpack() {
        check(host.get() in setOf("linux", "windows", "macos")) { "Unsupported NativeKit desktop host" }
        val windows = host.get() == "windows"
        val macos = host.get() == "macos"
        verify(runtime.get().asFile, sha256.get())
        if (windows || macos) {
            check(sdl.isPresent && sdlSha256.isPresent) { "This host requires the packaged SDL2 runtime" }
            verify(sdl.get().asFile, sdlSha256.get())
        }
        val runtimeEvidence = if (windows) ZipFile(runtime.get().asFile).use(::windowsRuntimeEvidence) else emptyMap()
        val staging = File(temporaryDir, "resources").apply { deleteRecursively(); mkdirs() }
        var total = 0L
        val paths = mutableSetOf<String>()
        fun extract(archive: File, kind: String) {
            ZipFile(archive).use { zip ->
                zip.entries().asSequence().filterNot { it.isDirectory || it.name.startsWith("META-INF/") }.forEach { entry ->
                    val name = entry.name
                    check(!name.contains('\\') && name.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Invalid NativeKit resource path" }
                    val target = when {
                        kind == "fonts" && name.startsWith("fonts/") -> (if (macos) "Resources/" else "resources/") + name
                        kind == "sdl" && windows && name == "SDL2.dll" -> name
                        kind == "sdl" && windows && name in setOf("README-SDL.txt", ".git-hash") -> "resources/licenses/SDL2/$name"
                        kind == "sdl" && macos && name in setOf("lib/libSDL2.dylib", "SDL2.framework/Versions/A/SDL2") -> "Frameworks/libSDL2.dylib"
                        kind == "sdl" && macos && name in setOf("README-SDL.txt", "LICENSE.txt") -> "Resources/licenses/SDL2/$name"
                        kind == "sdl" && macos && (name.startsWith("licenses/") || name == "runtime.properties") -> "Resources/licenses/SDL2/$name"
                        kind == "runtime" && windows && name == "lib/nativekit_runtime.dll" -> "nativekit_runtime.dll"
                        kind == "runtime" && windows && name.lowercase(Locale.ROOT) in runtimeEvidence && name.lowercase(Locale.ROOT).startsWith("lib/") && name.endsWith(".dll", ignoreCase = true) -> name.substringAfter('/')
                        kind == "runtime" && macos && name == "lib/libnativekit_runtime.dylib" -> "Frameworks/libnativekit_runtime.dylib"
                        kind == "runtime" && !windows && !macos && name == "lib/libnativekit_runtime.so" -> name
                        kind == "runtime" && (name.startsWith("licenses/") || name in setOf("LICENSE.txt", "runtime.properties")) -> (if (macos) "Resources/" else "resources/") + "licenses/nativekit/$name"
                        else -> return@forEach
                    }
                    val key = if (windows || macos) target.lowercase(Locale.ROOT) else target
                    check(paths.add(key)) { "Duplicate NativeKit resource: $target" }
                    val destination = File(staging, target)
                    destination.parentFile.mkdirs()
                    val (size, actual) = streamDesktopEntry(zip, entry,
                        desktopEntryLimit(kind == "runtime" && windows && name == "lib/nativekit_runtime.dll"),
                        DESKTOP_TOTAL_LIMIT - total, destination)
                    total += size
                    if (kind == "runtime" && runtimeEvidence.isNotEmpty() && name.lowercase(Locale.ROOT) != "licenses/package.json") {
                        val expected = checkNotNull(runtimeEvidence[name.lowercase(Locale.ROOT)]) { "Missing Windows runtime package evidence" }
                        check(actual == expected) { "Windows runtime package entry hash mismatch" }
                    }
                }
            }
        }
        try {
            extract(runtime.get().asFile, "runtime"); extract(fonts.get().asFile, "fonts")
            if (windows || macos) extract(sdl.get().asFile, "sdl")
            val fontRoot = if (macos) "Resources/fonts/" else "resources/fonts/"
            val required = listOf(if (windows) "nativekit_runtime.dll" else if (macos) "Frameworks/libnativekit_runtime.dylib" else "lib/libnativekit_runtime.so") +
                listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf").map { fontRoot + it } +
                if (windows) listOf("SDL2.dll", "resources/licenses/SDL2/README-SDL.txt") else if (macos) listOf("Frameworks/libSDL2.dylib") else emptyList()
            for (name in required) check(File(staging, name).isFile) { "NativeKit desktop resource is missing: $name" }
            if (macos) check(File(staging, "Resources/licenses/SDL2").walkTopDown().any { it.isFile }) { "NativeKit macOS SDL license is missing" }
            if (windows) {
                verify(runtime.get().asFile, sha256.get())
                val output = directory.get().asFile.absoluteFile
                val parent = checkNotNull(output.parentFile).apply { mkdirs() }
                val replacement = Files.createTempDirectory(parent.toPath(), ".nativekit-stage-").toFile()
                val backup = Files.createTempDirectory(parent.toPath(), ".nativekit-backup-").toFile()
                check(backup.delete()) { "Cannot reserve NativeKit resource backup" }
                var previousMoved = false
                var installed = false
                try {
                    project.sync { it.from(staging); it.into(replacement) }
                    if (output.exists()) {
                        Files.move(output.toPath(), backup.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        previousMoved = true
                    }
                    try {
                        Files.move(replacement.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        installed = true
                    } catch (error: Throwable) {
                        if (previousMoved) try {
                            Files.move(backup.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE)
                            previousMoved = false
                        } catch (rollback: Throwable) { error.addSuppressed(rollback) }
                        throw error
                    }
                } finally {
                    replacement.deleteRecursively()
                    if (installed && previousMoved) backup.deleteRecursively()
                }
            } else project.sync { it.from(staging); it.into(directory) }
        } finally { staging.deleteRecursively() }
    }
}

/** Runs only for macOS native linking; archive staging remains portable and independently inspectable. */
public abstract class VerifyMacRuntimeLinkage : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) public abstract val runtime: RegularFileProperty
    @TaskAction public fun verify() {
        requireAppleToolchain()
        verifyMacRuntime(runtime.get().asFile)
    }
    private fun verifyMacRuntime(file: File) {
        fun inspect(tool: String, vararg arguments: String): String {
            val output = File(temporaryDir, "mac-runtime-$tool.txt")
            val process = ProcessBuilder(listOf("xcrun", tool) + arguments + file.absolutePath)
                .redirectErrorStream(true).redirectOutput(output).start()
            try {
                check(process.waitFor(30, TimeUnit.SECONDS)) { "Timed out inspecting NativeKit macOS runtime with $tool" }
                check(process.exitValue() == 0) { "Cannot inspect NativeKit macOS runtime with $tool; check the matching SDK artifact and Xcode" }
                check(output.length() <= 4L * 1024 * 1024) { "NativeKit macOS runtime inspection exceeds its output budget" }
                return output.readText()
            } finally {
                if (process.isAlive) { process.destroyForcibly(); process.waitFor() }
                output.delete()
            }
        }
        // Never patch an incompatible producer artifact in-place: its checksum and bundled bytes stay intact.
        validateMacRuntimeInstallNames(inspect("otool", "-D"))
        validateMacRuntimeExports(inspect("nm", "-gUj"))
    }
}

/** The SDK generates native entrypoints; the application implements NativeKitApplication once. */
public class NativeKitDesktopPlugin : Plugin<Project> {
    override fun apply(project: Project): Unit = with(project) {
        pluginManager.apply(NativeKitBasePlugin::class.java)
        val extension = extensions.getByType(NativeKitApplicationExtension::class.java)
        val kotlin = extensions.getByType(KotlinMultiplatformExtension::class.java)
        val version = nativeKitVersion()
        val manifest = Properties().apply { NativeKitDesktopPlugin::class.java.getResourceAsStream("/nativekit-runtime.properties")!!.use(::load) }
        fun launcher(name: String, host: String, path: String) = tasks.register(name, GenerateDesktopLauncher::class.java) {
            it.applicationFactory.set(extension.applicationFactory); it.applicationId.set(extension.applicationId); it.label.set(extension.label)
            it.width.set(extension.windowWidth); it.height.set(extension.windowHeight)
            it.backend.set(extension.desktopBackend); it.software.set(extension.desktopSoftware); it.host.set(host)
            it.linuxHost.set(extension.linuxHost)
            it.webView.set(extension.webView)
            it.directory.set(layout.buildDirectory.dir(path))
        }
        val linuxLauncher = launcher("generateNativeKitDesktopLauncher", "linux", "generated/nativekit/desktop-launcher")
        val windowsLauncher = launcher("generateNativeKitWindowsLauncher", "windows", "generated/nativekit/windows-launcher")
        val macLauncher = launcher("generateNativeKitMacOSLauncher", "macos", "generated/nativekit/macos-launcher")
        val appleTools = appleToolchain(project)
        val macPlist = tasks.register("generateNativeKitMacOSInfoPlist", GenerateMacInfoPlist::class.java) {
            it.applicationId.set(extension.applicationId); it.label.set(extension.label)
            it.versionName.set(extension.versionName); it.versionCode.set(extension.versionCode); it.minimumVersion.set(extension.macosMinimumVersion)
            it.camera.set(extension.camera); it.microphone.set(extension.microphone)
            it.cameraUsageDescription.set(extension.cameraUsageDescription); it.microphoneUsageDescription.set(extension.microphoneUsageDescription)
            it.output.set(layout.buildDirectory.file("generated/nativekit/macos/Info.plist"))
        }
        val fonts = configurations.create("nativeKitDesktopFonts") { it.isCanBeConsumed = false; it.isTransitive = false }
        dependencies.add(fonts.name, "com.github.timscriptov.nativekit:text:$version:resources@jar")
        // Register variants before Kotlin finalizes its target model.
        listOf("linuxX64", "linuxArm64", "mingwX64", "macosArm64", "macosX64").forEach { name ->
            val windows = name == "mingwX64"
            val macos = name.startsWith("macos")
            val target = when (name) { "linuxArm64" -> kotlin.linuxArm64(); "mingwX64" -> kotlin.mingwX64(); "macosArm64" -> kotlin.macosArm64(); "macosX64" -> kotlin.macosX64(); else -> kotlin.linuxX64() }
            val capital = name.replaceFirstChar(Char::uppercaseChar)
            val main = target.compilations.getByName("main")
            main.defaultSourceSet.kotlin.srcDir((if (windows) windowsLauncher else if (macos) macLauncher else linuxLauncher).flatMap { it.directory })
            val runtime = configurations.create("nativeKitDesktopRuntime$capital") { it.isCanBeConsumed = false; it.isTransitive = false }
            dependencies.add(runtime.name, "com.github.timscriptov.nativekit:runtime-${name.lowercase()}:$version@zip")
            val sdl = if (windows || macos) configurations.create("nativeKitDesktopSdl$capital") {
                it.isCanBeConsumed = false; it.isTransitive = false
            }.also { dependencies.add(it.name, "com.github.timscriptov.nativekit:${if (windows) "runtime-sdl2-mingwx64" else "runtime-sdl2-macos"}:$version@zip") } else null
            val resourcesDirectory = layout.buildDirectory.dir("generated/nativekit/desktop-resources/$name")
            val resources = tasks.register("prepareNativeKitDesktopResources$capital", PrepareDesktopResources::class.java) {
                if (macos) it.dependsOn(appleTools)
                it.runtime.set(layout.file(provider { runtime.singleFile })); it.fonts.set(layout.file(provider { fonts.singleFile }))
                it.sha256.set(manifest.getProperty("$name.sha256")); it.host.set(if (windows) "windows" else if (macos) "macos" else "linux")
                if (sdl != null) {
                    if (macos) {
                        fun selectedHash(): String {
                            val customArchive = extension.macosSdlArchive.orNull
                            val customHash = extension.macosSdlSha256.orNull
                            check((customArchive == null) == (customHash == null)) { "Set both macosSdlArchive and macosSdlSha256 together" }
                            return customHash ?: checkNotNull(manifest.getProperty("sdlMacOS.sha256")) { "Missing pinned macOS SDL checksum; use matching macosSdlArchive and macosSdlSha256 overrides" }
                        }
                        it.sdl.set(layout.file(provider { selectedHash(); extension.macosSdlArchive.orNull?.asFile ?: sdl.singleFile }))
                        it.sdlSha256.set(provider { selectedHash() })
                    } else { it.sdl.set(layout.file(provider { sdl.singleFile })); it.sdlSha256.set(manifest.getProperty("desktopSdl.mingwX64.sha256")) }
                }
                it.directory.set(resourcesDirectory)
                it.doFirst {
                    val selected = configurations.getByName(main.compileDependencyConfigurationName).incoming.resolutionResult.allComponents
                        .mapNotNull { component -> component.id as? ModuleComponentIdentifier }
                        .filter { component -> component.group == "com.github.timscriptov.nativekit" }
                    check(selected.all { component -> component.version == version }) { "NativeKit desktop plugin and SDK libraries must use the same release ($version)" }
                }
            }
            val runtimeLinkage = if (macos) tasks.register("verifyNativeKitMacRuntime$capital", VerifyMacRuntimeLinkage::class.java) {
                it.dependsOn(appleTools, resources)
                it.runtime.set(resources.flatMap { task -> task.directory.file("Frameworks/libnativekit_runtime.dylib") })
            } else null
            val helper = if (!macos) {
                val artifact = configurations.create("nativeKitDesktopWebView$capital") { it.isCanBeConsumed = false; it.isTransitive = false }
                dependencies.add(artifact.name, "com.github.timscriptov.nativekit:runtime-webview-${name.lowercase()}:$version@zip")
                tasks.register("prepareNativeKitDesktopWebView$capital", PrepareWebViewHelper::class.java) {
                    val selected = provider {
                        val host = extension.linuxHost.get()
                        require(host in setOf("sdl", "gtk", "auto")) { "nativekit.linuxHost must be sdl, gtk or auto" }
                        require(windows || !extension.webView.get() || host != "sdl") { "Linux WebView requires nativekit.linuxHost=gtk or auto" }
                        extension.webView.get() || !windows && host in setOf("gtk", "auto")
                    }
                    it.requested.set(selected)
                    it.archives.from(provider {
                        if (selected.get()) {
                            checkNotNull(manifest.getProperty("webview.$name.sha256")) { "Missing trusted WebView helper pin for $name; rebuild and publish a matching SDK artifact" }
                            listOf(artifact.singleFile)
                        } else emptyList<File>()
                    })
                    it.sha256.set(provider { if (selected.get()) checkNotNull(manifest.getProperty("webview.$name.sha256")) { "Missing trusted WebView helper pin for $name; rebuild and publish a matching SDK artifact" } else "" })
                    it.target.set(name); it.sdkVersion.set(version)
                    it.directory.set(layout.buildDirectory.dir("generated/nativekit/desktop-webview/$name"))
                }
            } else null
            target.binaries.executable {
                baseName = "nativekit-app"; entryPoint = "com.mcal.nativekit.launcher.main"
                if (windows) linkerOpts("-Wl,--subsystem,windows")
                else if (macos) {
                    val binary = this
                    project.afterEvaluate {
                        val minimum = extension.macosMinimumVersion.get(); validateAppleMinimum(minimum, false)
                        binary.freeCompilerArgs += "-Xoverride-konan-properties=minVersion.macos=$minimum"
                    }
                    linkerOpts("-rpath", "@executable_path/../Frameworks")
                    listOf("Cocoa", "AppKit", "Foundation", "QuartzCore", "CoreGraphics", "Metal", "AVFoundation", "AudioToolbox", "CoreAudio", "Security").forEach { linkerOpts("-framework", it) }
                    val stagedRuntime = resources.flatMap { it.directory.file("Frameworks/libnativekit_runtime.dylib") }
                    // A location provider is safe when KGP queries arguments before task execution.
                    val runtimePath = resourcesDirectory.map { it.file("Frameworks/libnativekit_runtime.dylib") }
                    linkTaskProvider.configure { link ->
                        link.dependsOn(appleTools, resources, checkNotNull(runtimeLinkage))
                        // Track bytes as well as arguments: changing Root must invalidate an otherwise unchanged link.
                        link.inputs.file(stagedRuntime).withPropertyName("nativeKitMacRuntime").withPathSensitivity(PathSensitivity.NONE)
                        link.toolOptions.freeCompilerArgs.addAll(runtimePath.map { macRuntimeCompilerArguments(it.asFile) })
                    }
                } else linkerOpts("-Wl,-rpath,\$ORIGIN/lib")
                val variant = buildType.name.lowercase().replaceFirstChar(Char::uppercaseChar)
                if (macos) {
                    val unsigned = tasks.register("assembleNativeKit${capital}${variant}Unsigned", AssembleAppleBundle::class.java) {
                        it.dependsOn(linkTaskProvider, resources, macPlist, appleTools)
                        it.executable.set(layout.file(provider { outputFile })); it.plist.set(macPlist.flatMap { task -> task.output })
                        it.resources.set(resources.flatMap { task -> task.directory }); it.ios.set(false)
                        it.bundle.set(layout.buildDirectory.dir("install/$name/${buildType.name.lowercase()}/NativeKit.app"))
                    }
                    tasks.register("signNativeKit${capital}${variant}", SignAppleBundle::class.java) {
                        it.dependsOn(unsigned, appleTools); it.unsignedBundle.set(unsigned.flatMap { task -> task.bundle })
                        it.identity.set(extension.appleSigningIdentity); it.iosDevice.set(false); it.applicationId.set(extension.applicationId)
                        it.signedBundle.set(layout.buildDirectory.dir("signed/$name/${buildType.name.lowercase()}/NativeKit.app"))
                    }
                    return@executable
                }
                val install = tasks.register("installNativeKit$capital$variant", Sync::class.java) {
                    it.dependsOn(linkTaskProvider, resources)
                    it.from(outputFile); it.from(resources)
                    if (helper != null) { it.dependsOn(helper); it.from(helper) }
                    it.into(layout.buildDirectory.dir("install/$name/${buildType.name.lowercase()}"))
                    it.doLast { task ->
                        val root = (task as Sync).destinationDir
                        if (!windows) check(File(root, outputFile.name).setExecutable(true, false)) { "Cannot mark NativeKit application executable" }
                    }
                }
                runTaskProvider?.configure {
                    it.dependsOn(install); it.executable(File(install.get().destinationDir, outputFile.name)); it.workingDir(install.get().destinationDir)
                }
            }
        }
        kotlin.applyDefaultHierarchyTemplate()
    }
}
