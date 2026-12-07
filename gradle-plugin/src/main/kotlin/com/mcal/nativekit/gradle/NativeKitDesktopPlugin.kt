package com.mcal.nativekit.gradle

import org.gradle.api.*
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.file.*
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipFile

@CacheableTask
public abstract class GenerateDesktopLauncher : DefaultTask() {
    @get:Input public abstract val applicationFactory: Property<String>
    @get:Input public abstract val label: Property<String>
    @get:Input public abstract val width: Property<Int>
    @get:Input public abstract val height: Property<Int>
    @get:Input public abstract val backend: Property<String>
    @get:Input public abstract val software: Property<Boolean>
    @get:Input public abstract val host: Property<String>
    @get:OutputDirectory public abstract val directory: DirectoryProperty
    init { host.convention("linux") }
    @TaskAction public fun generate() {
        val factory = applicationFactory.get()
        require(factory.matches(Regex("[A-Za-z_][A-Za-z_0-9]*(\\.[A-Za-z_][A-Za-z_0-9]*)+"))) { "Invalid commonMain applicationFactory" }
        require(width.get() in 1..8192 && height.get() in 1..8192) { "Window dimensions must be in 1..8192" }
        require(host.get() in setOf("linux", "windows")) { "Unsupported NativeKit desktop host" }
        val windows = host.get() == "windows"
        val backends = if (windows) setOf("Auto", "DirectX12", "Vulkan", "OpenGL") else setOf("Auto", "Vulkan", "OpenGL")
        require(backend.get() in backends) { "Unsupported ${host.get()} backend: ${backend.get()}" }
        val title = buildString {
            for (char in label.get()) when (char) {
                '\\', '"', '$' -> { append('\\'); append(char) }
                in '\u0000'..'\u001f', '\u007f' -> append("\\u%04x".format(char.code))
                else -> append(char)
            }
        }
        val entry = if (windows) "com.mcal.platform.windows.NativeKitWindows" else "com.mcal.platform.linux.NativeKitLinux"
        val options = if (windows) "com.mcal.platform.windows.WindowsWindowOptions" else "com.mcal.platform.linux.LinuxWindowOptions"
        File(directory.get().asFile, "NativeKitDesktopEntry.kt").apply {
            parentFile.mkdirs()
            writeText("""
                package com.mcal.nativekit.launcher
                fun main() {
                    $entry.run($factory(), $options(
                        title = "$title", width = ${width.get()}, height = ${height.get()},
                        backend = com.mcal.rhi.WgpuBackend.${backend.get()}, software = ${software.get()},
                    ))
                }
            """.trimIndent() + "\n")
        }
    }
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
        check(host.get() in setOf("linux", "windows")) { "Unsupported NativeKit desktop host" }
        val windows = host.get() == "windows"
        verify(runtime.get().asFile, sha256.get())
        if (windows) {
            check(sdl.isPresent && sdlSha256.isPresent) { "Windows requires the packaged SDL2 runtime" }
            verify(sdl.get().asFile, sdlSha256.get())
        }
        val staging = File(temporaryDir, "resources").apply { deleteRecursively(); mkdirs() }
        var total = 0L
        val paths = mutableSetOf<String>()
        fun extract(archive: File, kind: String) {
            ZipFile(archive).use { zip ->
                zip.entries().asSequence().filterNot { it.isDirectory || it.name.startsWith("META-INF/") }.forEach { entry ->
                    val name = entry.name
                    check(!name.contains('\\') && name.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Invalid NativeKit resource path" }
                    val target = when {
                        kind == "fonts" && name.startsWith("fonts/") -> "resources/$name"
                        kind == "sdl" && name == "SDL2.dll" -> name
                        kind == "sdl" && name in setOf("README-SDL.txt", ".git-hash") -> "resources/licenses/SDL2/$name"
                        kind == "runtime" && windows && name == "lib/nativekit_runtime.dll" -> "nativekit_runtime.dll"
                        kind == "runtime" && !windows && name == "lib/libnativekit_runtime.so" -> name
                        kind == "runtime" && (name.startsWith("licenses/") || name in setOf("LICENSE.txt", "runtime.properties")) -> "resources/licenses/nativekit/$name"
                        else -> return@forEach
                    }
                    val key = if (windows) target.lowercase(Locale.ROOT) else target
                    check(paths.add(key)) { "Duplicate NativeKit resource: $target" }
                    val bytes = zip.getInputStream(entry).use { it.readNBytes(32 * 1024 * 1024 + 1) }
                    total += bytes.size
                    check(bytes.size <= 32 * 1024 * 1024 && total <= 128L * 1024 * 1024) { "NativeKit resources exceed their byte budget" }
                    val destination = File(staging, target)
                    destination.parentFile.mkdirs(); destination.writeBytes(bytes)
                }
            }
        }
        try {
            extract(runtime.get().asFile, "runtime"); extract(fonts.get().asFile, "fonts")
            if (windows) extract(sdl.get().asFile, "sdl")
            val required = listOf(if (windows) "nativekit_runtime.dll" else "lib/libnativekit_runtime.so",
                "resources/fonts/Inter.ttf", "resources/fonts/JetBrainsMono-Regular.ttf", "resources/fonts/NotoSerif.ttf",
                "resources/fonts/NotoSansArabic.ttf", "resources/fonts/NotoSansHebrew.ttf") +
                if (windows) listOf("SDL2.dll", "resources/licenses/SDL2/README-SDL.txt") else emptyList()
            for (name in required) check(File(staging, name).isFile) { "NativeKit desktop resource is missing: $name" }
            project.sync { it.from(staging); it.into(directory) }
        } finally { staging.deleteRecursively() }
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
            it.applicationFactory.set(extension.applicationFactory); it.label.set(extension.label)
            it.width.set(extension.windowWidth); it.height.set(extension.windowHeight)
            it.backend.set(extension.desktopBackend); it.software.set(extension.desktopSoftware); it.host.set(host)
            it.directory.set(layout.buildDirectory.dir(path))
        }
        val linuxLauncher = launcher("generateNativeKitDesktopLauncher", "linux", "generated/nativekit/desktop-launcher")
        val windowsLauncher = launcher("generateNativeKitWindowsLauncher", "windows", "generated/nativekit/windows-launcher")
        val fonts = configurations.create("nativeKitDesktopFonts") { it.isCanBeConsumed = false; it.isTransitive = false }
        dependencies.add(fonts.name, "com.github.timscriptov.nativekit:text:$version:resources@jar")
        // Register variants before Kotlin finalizes its target model.
        listOf("linuxX64", "linuxArm64", "mingwX64").forEach { name ->
            val windows = name == "mingwX64"
            val target = when (name) { "linuxArm64" -> kotlin.linuxArm64(); "mingwX64" -> kotlin.mingwX64(); else -> kotlin.linuxX64() }
            val capital = name.replaceFirstChar(Char::uppercaseChar)
            val main = target.compilations.getByName("main")
            main.defaultSourceSet.kotlin.srcDir((if (windows) windowsLauncher else linuxLauncher).flatMap { it.directory })
            val runtime = configurations.create("nativeKitDesktopRuntime$capital") { it.isCanBeConsumed = false; it.isTransitive = false }
            dependencies.add(runtime.name, "com.github.timscriptov.nativekit:runtime-${name.lowercase()}:$version@zip")
            val sdl = if (windows) configurations.create("nativeKitDesktopSdl$capital") {
                it.isCanBeConsumed = false; it.isTransitive = false
            }.also { dependencies.add(it.name, "com.github.timscriptov.nativekit:runtime-sdl2-mingwx64:$version@zip") } else null
            val resources = tasks.register("prepareNativeKitDesktopResources$capital", PrepareDesktopResources::class.java) {
                it.runtime.set(layout.file(provider { runtime.singleFile })); it.fonts.set(layout.file(provider { fonts.singleFile }))
                it.sha256.set(manifest.getProperty("$name.sha256")); it.host.set(if (windows) "windows" else "linux")
                if (sdl != null) {
                    it.sdl.set(layout.file(provider { sdl.singleFile })); it.sdlSha256.set(manifest.getProperty("desktopSdl.mingwX64.sha256"))
                }
                it.directory.set(layout.buildDirectory.dir("generated/nativekit/desktop-resources/$name"))
                it.doFirst {
                    val selected = configurations.getByName(main.compileDependencyConfigurationName).incoming.resolutionResult.allComponents
                        .mapNotNull { component -> component.id as? ModuleComponentIdentifier }
                        .filter { component -> component.group == "com.github.timscriptov.nativekit" }
                    check(selected.all { component -> component.version == version }) { "NativeKit desktop plugin and SDK libraries must use the same release ($version)" }
                }
            }
            target.binaries.executable {
                baseName = "nativekit-app"; entryPoint = "com.mcal.nativekit.launcher.main"
                if (windows) linkerOpts("-Wl,--subsystem,windows")
                else linkerOpts("-Wl,-rpath,\$ORIGIN/lib")
                val variant = buildType.name.lowercase().replaceFirstChar(Char::uppercaseChar)
                val install = tasks.register("installNativeKit$capital$variant", Sync::class.java) {
                    it.dependsOn(linkTaskProvider, resources)
                    it.from(outputFile); it.from(resources)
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
