package com.mcal.nativekit.gradle

import org.gradle.api.*
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.file.*
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import java.io.File
import java.security.MessageDigest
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
    @get:OutputDirectory public abstract val directory: DirectoryProperty
    @TaskAction public fun generate() {
        val factory = applicationFactory.get()
        require(factory.matches(Regex("[A-Za-z_][A-Za-z_0-9]*(\\.[A-Za-z_][A-Za-z_0-9]*)+"))) { "Invalid commonMain applicationFactory" }
        require(width.get() in 1..8192 && height.get() in 1..8192) { "Window dimensions must be in 1..8192" }
        require(backend.get() in setOf("Auto", "Vulkan", "OpenGL")) { "Linux backend must be Auto, Vulkan or OpenGL" }
        val title = buildString {
            for (char in label.get()) when (char) {
                '\\', '"', '$' -> { append('\\'); append(char) }
                in '\u0000'..'\u001f', '\u007f' -> append("\\u%04x".format(char.code))
                else -> append(char)
            }
        }
        File(directory.get().asFile, "NativeKitDesktopEntry.kt").apply {
            parentFile.mkdirs()
            writeText("""
                package com.mcal.nativekit.launcher
                fun main() {
                    com.mcal.platform.linux.NativeKitLinux.run($factory(), com.mcal.platform.linux.LinuxWindowOptions(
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
    @get:OutputDirectory public abstract val directory: DirectoryProperty
    @TaskAction public fun unpack() {
        val hash = MessageDigest.getInstance("SHA-256")
        runtime.get().asFile.inputStream().buffered().use { input ->
            val block = ByteArray(64 * 1024)
            while (true) { val n = input.read(block); if (n < 0) break; hash.update(block, 0, n) }
        }
        check(hash.digest().joinToString("") { "%02x".format(it) } == sha256.get()) { "NativeKit runtime checksum mismatch" }
        val staging = File(temporaryDir, "resources").apply { deleteRecursively(); mkdirs() }
        var total = 0L
        fun extract(archive: File, fontArchive: Boolean) {
            ZipFile(archive).use { zip ->
                zip.entries().asSequence().filterNot { it.isDirectory || it.name.startsWith("META-INF/") }.forEach { entry ->
                    val name = entry.name
                    check(!name.contains('\\') && name.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Invalid NativeKit resource path" }
                    val target = when {
                        fontArchive && name.startsWith("fonts/") -> "resources/$name"
                        !fontArchive && name == "lib/libnativekit_runtime.so" -> name
                        !fontArchive && (name.startsWith("licenses/") || name in setOf("LICENSE.txt", "runtime.properties")) -> "resources/licenses/nativekit/$name"
                        else -> return@forEach
                    }
                    val bytes = zip.getInputStream(entry).use { it.readNBytes(32 * 1024 * 1024 + 1) }
                    total += bytes.size
                    check(bytes.size <= 32 * 1024 * 1024 && total <= 128L * 1024 * 1024) { "NativeKit resources exceed their byte budget" }
                    val destination = File(staging, target)
                    check(!destination.exists()) { "Duplicate NativeKit resource: $target" }
                    destination.parentFile.mkdirs(); destination.writeBytes(bytes)
                }
            }
        }
        try {
            extract(runtime.get().asFile, false); extract(fonts.get().asFile, true)
            for (name in listOf("lib/libnativekit_runtime.so", "resources/fonts/Inter.ttf", "resources/fonts/JetBrainsMono-Regular.ttf",
                "resources/fonts/NotoSerif.ttf", "resources/fonts/NotoSansArabic.ttf", "resources/fonts/NotoSansHebrew.ttf")) {
                check(File(staging, name).isFile) { "NativeKit desktop resource is missing: $name" }
            }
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
        val launcher = tasks.register("generateNativeKitDesktopLauncher", GenerateDesktopLauncher::class.java) {
            it.applicationFactory.set(extension.applicationFactory); it.label.set(extension.label)
            it.width.set(extension.windowWidth); it.height.set(extension.windowHeight)
            it.backend.set(extension.desktopBackend); it.software.set(extension.desktopSoftware)
            it.directory.set(layout.buildDirectory.dir("generated/nativekit/desktop-launcher"))
        }
        val fonts = configurations.create("nativeKitDesktopFonts") { it.isCanBeConsumed = false; it.isTransitive = false }
        dependencies.add(fonts.name, "com.github.timscriptov.nativekit:text:$version:resources@jar")
        // Register both Linux variants before Kotlin finalizes its target model.
        listOf("linuxX64", "linuxArm64").forEach { name ->
                val target = when (name) { "linuxArm64" -> kotlin.linuxArm64(); else -> kotlin.linuxX64() }
                val capital = name.replaceFirstChar(Char::uppercaseChar)
                val main = target.compilations.getByName("main")
                main.defaultSourceSet.kotlin.srcDir(launcher.flatMap { it.directory })
                val runtime = configurations.create("nativeKitDesktopRuntime$capital") { it.isCanBeConsumed = false; it.isTransitive = false }
                dependencies.add(runtime.name, "com.github.timscriptov.nativekit:runtime-${name.lowercase()}:$version@zip")
                val resources = tasks.register("prepareNativeKitDesktopResources$capital", PrepareDesktopResources::class.java) {
                    it.runtime.set(layout.file(provider { runtime.singleFile }))
                    it.fonts.set(layout.file(provider { fonts.singleFile }))
                    it.sha256.set(manifest.getProperty("$name.sha256"))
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
                    // Common QR/ZIP factories discover the packaged combined engine,
                    // including when the installed executable starts from another directory.
                    linkerOpts("-Wl,-rpath,\$ORIGIN/lib")
                    val variant = buildType.name.lowercase().replaceFirstChar(Char::uppercaseChar)
                    val install = tasks.register("installNativeKit$capital$variant", Sync::class.java) {
                        it.dependsOn(linkTaskProvider, resources)
                        it.from(outputFile); it.from(resources)
                        it.into(layout.buildDirectory.dir("install/$name/${buildType.name.lowercase()}"))
                        it.doLast { task ->
                            val root = (task as Sync).destinationDir
                            check(File(root, outputFile.name).setExecutable(true, false)) { "Cannot mark NativeKit application executable" }
                        }
                    }
                    runTaskProvider?.configure {
                        it.dependsOn(install)
                        it.executable(File(install.get().destinationDir, outputFile.name))
                        it.workingDir(install.get().destinationDir)
                    }
                }
        }
        kotlin.applyDefaultHierarchyTemplate()
    }
}
