package com.mcal.nativekit.gradle

import org.gradle.api.*
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.file.*
import org.gradle.api.provider.Property
import org.gradle.api.tasks.*
import org.gradle.api.tasks.TaskProvider
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.SimpleFileVisitor
import java.nio.file.FileVisitResult
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.zip.ZipFile
import java.util.Properties

internal fun validateAppleFactory(factory: String) {
    val keywords = setOf("as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "import", "in", "interface", "is", "null", "object", "package", "return", "super", "this", "throw", "true", "try", "typealias", "typeof", "val", "var", "when", "while")
    require(factory.length <= 1024 && factory.matches(Regex("[A-Za-z_][A-Za-z_0-9]*(\\.[A-Za-z_][A-Za-z_0-9]*)+")) &&
        factory.split('.').none { it in keywords || it.all { char -> char == '_' } }) { "Invalid commonMain applicationFactory" }
}
internal fun validateAppleMinimum(minimum: String, ios: Boolean) {
    require(minimum.length <= 16 && minimum.matches(Regex("[0-9]+\\.[0-9]+"))) { "Invalid Apple minimum OS version" }
    val pieces = minimum.split('.').map { it.toIntOrNull() ?: error("Invalid Apple minimum OS version") }
    require(pieces[0] >= if (ios) 13 else 11) { "Apple minimum OS version is below the SDK baseline" }
}

internal fun appleXml(value: String): String {
    val result = StringBuilder()
    var index = 0
    while (index < value.length) {
        val ch = value[index]
        when {
            Character.isHighSurrogate(ch) -> {
                require(index + 1 < value.length && Character.isLowSurrogate(value[index + 1])) { "Invalid Unicode in Apple metadata" }
                result.append(ch); result.append(value[++index])
            }
            Character.isLowSurrogate(ch) || ch.code < 32 && ch !in "\t\n\r" || ch.code in 0xfffe..0xffff -> error("Invalid XML character in Apple metadata")
            ch == '&' -> result.append("&amp;")
            ch == '<' -> result.append("&lt;")
            ch == '>' -> result.append("&gt;")
            ch == '"' -> result.append("&quot;")
            ch == '\'' -> result.append("&apos;")
            else -> result.append(ch)
        }
        index++
    }
    return result.toString()
}
internal fun appleInfoPlist(id: String, label: String, version: String, build: Int, minimum: String,
    camera: Boolean, microphone: Boolean, cameraPurpose: String, microphonePurpose: String, ios: Boolean): String {
    require(id.length <= 255 && id.matches(Regex("[A-Za-z][A-Za-z0-9-]*(\\.[A-Za-z0-9-]+)+"))) { "Invalid Apple bundle identifier" }
    require(label.isNotBlank() && label.length <= 256 && version.length <= 32 && version.matches(Regex("[0-9]+(\\.[0-9]+){0,2}")) && build > 0) { "Invalid Apple bundle metadata" }
    validateAppleMinimum(minimum, ios)
    if (camera) require(cameraPurpose.isNotBlank() && cameraPurpose.length <= 1024) { "Camera usage description is required" }
    if (microphone) require(microphonePurpose.isNotBlank() && microphonePurpose.length <= 1024) { "Microphone usage description is required" }
    fun pair(key: String, value: String) = "    <key>$key</key><string>${appleXml(value)}</string>\n"
    return buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n<plist version=\"1.0\"><dict>\n")
        append(pair("CFBundleIdentifier", id)); append(pair("CFBundleName", label)); append(pair("CFBundleDisplayName", label))
        append(pair("CFBundleExecutable", "nativekit-app")); append(pair("CFBundlePackageType", "APPL"))
        append(pair("CFBundleShortVersionString", version)); append(pair("CFBundleVersion", build.toString()))
        append(pair(if (ios) "MinimumOSVersion" else "LSMinimumSystemVersion", minimum))
        if (ios) append("    <key>LSRequiresIPhoneOS</key><true/>\n")
        if (camera) append(pair("NSCameraUsageDescription", cameraPurpose))
        if (microphone) append(pair("NSMicrophoneUsageDescription", microphonePurpose))
        append("</dict></plist>\n")
    }
}

@CacheableTask
public abstract class GenerateAppleLauncher : DefaultTask() {
    @get:Input public abstract val applicationFactory: Property<String>
    @get:Input public abstract val applicationId: Property<String>
    @get:Input public abstract val label: Property<String>
    @get:Input public abstract val versionName: Property<String>
    @get:Input public abstract val versionCode: Property<Int>
    @get:Input public abstract val minimumVersion: Property<String>
    @get:Input public abstract val camera: Property<Boolean>
    @get:Input public abstract val microphone: Property<Boolean>
    @get:Input public abstract val cameraUsageDescription: Property<String>
    @get:Input public abstract val microphoneUsageDescription: Property<String>
    @get:OutputDirectory public abstract val directory: DirectoryProperty
    @TaskAction public fun generate() {
        val factory = applicationFactory.get()
        val id = validatedLauncherId(applicationId.get())
        validateAppleFactory(factory)
        val plist = appleInfoPlist(applicationId.get(), label.get(), versionName.get(), versionCode.get(), minimumVersion.get(),
            camera.get(), microphone.get(), cameraUsageDescription.get(), microphoneUsageDescription.get(), true)
        val output = directory.get().asFile
        output.mkdirs()
        File(output, "Info.plist").writeText(plist)
        File(output, "NativeKitIOSLauncher.kt").writeText("""
            @file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)
            package com.mcal.nativekit.launcher
            import kotlinx.cinterop.*
            import platform.Foundation.*
            import platform.UIKit.*
            import com.mcal.platform.ios.NativeKitIOS
            import com.mcal.platform.ios.IOSWindowController
            import com.mcal.platform.withIdentity

            @ExportObjCClass("NativeKitGeneratedAppDelegate")
            class NativeKitGeneratedAppDelegate : UIResponder(), UIApplicationDelegateProtocol {
                private var hostWindow: UIWindow? = null
                private var controller: IOSWindowController? = null
                override fun application(application: UIApplication, didFinishLaunchingWithOptions: Map<Any?, *>?): Boolean {
                    val view = NativeKitIOS.createController($factory().withIdentity(com.mcal.platform.ApplicationIdentity("$id", "public")))
                    controller = view
                    hostWindow = UIWindow(frame = UIScreen.mainScreen.bounds).also {
                        it.rootViewController = view
                        it.makeKeyAndVisible()
                    }
                    return true
                }
                override fun applicationDidBecomeActive(application: UIApplication) { controller?.setApplicationActive(true) }
                override fun applicationWillResignActive(application: UIApplication) { controller?.setApplicationActive(false) }
                override fun applicationWillTerminate(application: UIApplication) { controller?.close(); controller = null; hostWindow = null }
            }
            fun main() { memScoped {
                val argv = allocArray<CPointerVar<ByteVar>>(2)
                argv[0] = "nativekit-app".cstr.getPointer(this)
                argv[1] = null
                autoreleasepool { UIApplicationMain(1, argv, null, "NativeKitGeneratedAppDelegate") }
            } }
        """.trimIndent() + "\n")
    }
}

/** Raw ld tokens; the archive remains a single argument even in paths containing spaces or commas. */
internal fun iosRuntimeCompilerArguments(archive: File): List<String> {
    require(archive.isAbsolute) { "The staged NativeKit iOS runtime path must be absolute" }
    return listOf("-force_load", archive.absolutePath,
        "-u", "_nk_runtime_lookup", "-u", "_nk_runtime_abi_version",
        "-exported_symbol", "_nk_runtime_lookup", "-exported_symbol", "_nk_runtime_abi_version")
        .flatMap { listOf("-linker-option", it) }
}

internal fun requireAppleToolchain() {
    check(System.getProperty("os.name").startsWith("Mac", ignoreCase = true)) { "Apple app linking and bundling require macOS and Xcode" }
    val process = ProcessBuilder("xcrun", "--find", "clang").redirectErrorStream(true).start()
    val output = process.inputStream.bufferedReader().use { it.readText() }
    check(process.waitFor() == 0) { "Xcode command line tools are required: $output" }
}
public abstract class VerifyAppleToolchain : DefaultTask() {
    @TaskAction public fun verify() { requireAppleToolchain() }
}
internal fun appleToolchain(project: Project): TaskProvider<VerifyAppleToolchain> =
    if ("verifyNativeKitAppleToolchain" in project.tasks.names) project.tasks.named("verifyNativeKitAppleToolchain", VerifyAppleToolchain::class.java)
    else project.tasks.register("verifyNativeKitAppleToolchain", VerifyAppleToolchain::class.java)
private fun replaceAppleBundle(stage: File, output: File) {
    output.parentFile.mkdirs()
    val backupRoot = Files.createTempDirectory(output.parentFile.toPath(), ".nativekit-backup-").toFile()
    val backup = File(backupRoot, "previous.app")
    var moved = false
    var published = false
    try {
        if (Files.exists(output.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            Files.move(output.toPath(), backup.toPath()); moved = true
        }
        try { Files.move(stage.toPath(), output.toPath()); published = true }
        catch (error: Throwable) {
            if (moved) try { Files.move(backup.toPath(), output.toPath()); moved = false } catch (restore: Throwable) {
                error.addSuppressed(IllegalStateException("Previous bundle retained at $backup", restore))
            }
            throw error
        }
    } finally { if (published || !moved) backupRoot.deleteRecursively() }
}
@CacheableTask
public abstract class GenerateMacInfoPlist : DefaultTask() {
    @get:Input public abstract val applicationId: Property<String>
    @get:Input public abstract val label: Property<String>
    @get:Input public abstract val versionName: Property<String>
    @get:Input public abstract val versionCode: Property<Int>
    @get:Input public abstract val minimumVersion: Property<String>
    @get:Input public abstract val camera: Property<Boolean>
    @get:Input public abstract val microphone: Property<Boolean>
    @get:Input public abstract val cameraUsageDescription: Property<String>
    @get:Input public abstract val microphoneUsageDescription: Property<String>
    @get:OutputFile public abstract val output: RegularFileProperty
    @TaskAction public fun generate() {
        val text = appleInfoPlist(applicationId.get(), label.get(), versionName.get(), versionCode.get(), minimumVersion.get(),
            camera.get(), microphone.get(), cameraUsageDescription.get(), microphoneUsageDescription.get(), false)
        output.get().asFile.apply { parentFile.mkdirs(); writeText(text) }
    }
}

/** Extract only known inputs, after checksum and traversal checks. Does not resolve network artifacts itself. */
@CacheableTask
public abstract class PrepareAppleResources : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) public abstract val runtime: RegularFileProperty
    @get:Input public abstract val sha256: Property<String>
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) public abstract val fonts: RegularFileProperty
    @get:OutputDirectory public abstract val directory: DirectoryProperty
    @TaskAction public fun unpack() {
        val source = runtime.get().asFile
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().buffered().use { input -> val buffer = ByteArray(65536); while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) } }
        check(digest.digest().joinToString("") { "%02x".format(it) } == sha256.get()) { "NativeKit Apple runtime checksum mismatch" }
        val stage = File(temporaryDir, "apple-resources").apply { deleteRecursively(); mkdirs() }
        val names = mutableSetOf<String>(); var total = 0L
        fun extract(file: File, fontArchive: Boolean) = ZipFile(file).use { zip ->
            zip.entries().asSequence().filterNot { it.isDirectory || it.name.startsWith("META-INF/") }.forEach { entry ->
                val name = entry.name
                check(!name.contains('\\') && name.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Invalid Apple resource path" }
                val path = when {
                    fontArchive && name.startsWith("fonts/") -> name
                    !fontArchive && name == "lib/libnativekit_runtime.a" -> name
                    !fontArchive && (name.startsWith("licenses/") || name in setOf("LICENSE.txt", "runtime.properties")) -> "licenses/nativekit/$name"
                    else -> return@forEach
                }
                check(names.add(path.lowercase())) { "Duplicate Apple resource: $path" }
                val bytes = zip.getInputStream(entry).use { it.readNBytes(128 * 1024 * 1024 + 1) }
                total += bytes.size
                check(bytes.size <= 128 * 1024 * 1024 && total <= 256L * 1024 * 1024) { "Apple resources exceed byte budget" }
                File(stage, path).apply { parentFile.mkdirs(); writeBytes(bytes) }
            }
        }
        try {
            extract(source, false); extract(fonts.get().asFile, true)
            val required = listOf("lib/libnativekit_runtime.a") + listOf("Inter.ttf", "JetBrainsMono-Regular.ttf", "NotoSerif.ttf", "NotoSansArabic.ttf", "NotoSansHebrew.ttf").map { "fonts/$it" }
            required.forEach { check(File(stage, it).isFile) { "NativeKit Apple resource is missing: $it" } }
            project.sync { it.from(stage); it.into(directory) }
        } finally { stage.deleteRecursively() }
    }
}

/** An unsigned, inspectable app bundle. Signing is a separate explicit task. */
public abstract class AssembleAppleBundle : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) public abstract val executable: RegularFileProperty
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) public abstract val plist: RegularFileProperty
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) public abstract val resources: DirectoryProperty
    @get:Input public abstract val ios: Property<Boolean>
    @get:OutputDirectory public abstract val bundle: DirectoryProperty
    @TaskAction public fun assemble() {
        requireAppleToolchain()
        val stage = File(temporaryDir, "NativeKit.app").apply { deleteRecursively(); mkdirs() }
        try {
            val base = if (ios.get()) stage else File(stage, "Contents").apply { mkdirs() }
            val bin = if (ios.get()) base else File(base, "MacOS").apply { mkdirs() }
            val target = File(bin, "nativekit-app")
            executable.get().asFile.copyTo(target, overwrite = true)
            check(target.setExecutable(true, false)) { "Cannot set Apple executable permission" }
            plist.get().asFile.copyTo(File(base, "Info.plist"), overwrite = true)
            if (ios.get()) {
                val fonts = File(resources.get().asFile, "fonts")
                check(fonts.isDirectory && fonts.copyRecursively(File(base, "fonts"), overwrite = true)) { "iOS fonts are missing" }
                File(resources.get().asFile, "licenses").takeIf { it.isDirectory }?.copyRecursively(File(base, "licenses"), overwrite = true)
            } else {
                val frameworks = File(resources.get().asFile, "Frameworks"); val appResources = File(resources.get().asFile, "Resources")
                check(File(frameworks, "libnativekit_runtime.dylib").isFile && File(frameworks, "libSDL2.dylib").isFile &&
                    File(appResources, "fonts/Inter.ttf").isFile) { "macOS runtime, SDL or fonts are missing" }
                check(frameworks.copyRecursively(File(base, "Frameworks"), overwrite = true))
                check(appResources.copyRecursively(File(base, "Resources"), overwrite = true))
                Files.createSymbolicLink(File(bin, "lib").toPath(), java.nio.file.Paths.get("../Frameworks"))
                Files.createSymbolicLink(File(bin, "resources").toPath(), java.nio.file.Paths.get("../Resources"))
            }
            // Move within the build filesystem preserves relative symlinks and permissions.
            replaceAppleBundle(stage, bundle.get().asFile)
        } finally { stage.deleteRecursively() }
    }
}

private fun appleCommand(arguments: List<String>): String {
    val process = ProcessBuilder(arguments).redirectErrorStream(true).start()
    val bytes = process.inputStream.use { it.readNBytes(1024 * 1024 + 1) }
    if (bytes.size > 1024 * 1024) { process.destroyForcibly(); error("Apple tool output exceeded limit") }
    val output = bytes.toString(Charsets.UTF_8)
    check(process.waitFor() == 0) { "Apple tool failed (${arguments.first()}): $output" }
    return output
}
private fun copyAppleTree(source: File, target: File) {
    val root = source.toPath(); val destination = target.toPath()
    Files.walkFileTree(root, object : SimpleFileVisitor<java.nio.file.Path>() {
        override fun preVisitDirectory(dir: java.nio.file.Path, attrs: BasicFileAttributes): FileVisitResult {
            Files.createDirectories(destination.resolve(root.relativize(dir))); return FileVisitResult.CONTINUE
        }
        override fun visitFile(file: java.nio.file.Path, attrs: BasicFileAttributes): FileVisitResult {
            val out = destination.resolve(root.relativize(file))
            if (Files.isSymbolicLink(file)) {
                val link = Files.readSymbolicLink(file)
                val relative = root.relativize(file).toString().replace('\\', '/')
                check(relative == "Contents/MacOS/lib" && link.toString() == "../Frameworks" ||
                    relative == "Contents/MacOS/resources" && link.toString() == "../Resources") { "Unexpected Apple bundle symlink" }
                Files.createSymbolicLink(out, link)
            } else Files.copy(file, out, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
            return FileVisitResult.CONTINUE
        }
    })
}
/** Signs a separate copy; the unsigned output is never changed. */
public abstract class SignAppleBundle : DefaultTask() {
    @get:InputDirectory @get:PathSensitive(PathSensitivity.RELATIVE) public abstract val unsignedBundle: DirectoryProperty
    @get:Input @get:Optional public abstract val identity: Property<String>
    @get:Input public abstract val iosDevice: Property<Boolean>
    @get:Input public abstract val applicationId: Property<String>
    @get:Input @get:Optional public abstract val developmentTeam: Property<String>
    @get:InputFile @get:Optional @get:PathSensitive(PathSensitivity.NONE) public abstract val provisioningProfile: RegularFileProperty
    @get:OutputDirectory public abstract val signedBundle: DirectoryProperty
    @TaskAction public fun sign() {
        requireAppleToolchain()
        val signer = identity.orNull?.takeIf { it.isNotBlank() } ?: error("An explicit appleSigningIdentity is required")
        val stage = File(temporaryDir, "signed/NativeKit.app").apply { parentFile.mkdirs(); deleteRecursively() }
        try {
            copyAppleTree(unsignedBundle.get().asFile, stage)
            var entitlements: File? = null
            if (iosDevice.get()) {
                val team = developmentTeam.orNull?.takeIf { it.matches(Regex("[A-Z0-9]{10}")) } ?: error("A valid iosDevelopmentTeam is required for device signing")
                val profile = provisioningProfile.orNull?.asFile ?: error("An iosProvisioningProfile is required for device signing")
                check(profile.length() in 1..4L * 1024 * 1024) { "Invalid iOS provisioning profile size" }
                val decoded = File(temporaryDir, "profile.plist")
                val output = appleCommand(listOf("security", "cms", "-D", "-i", profile.absolutePath))
                decoded.writeText(output)
                val profileTeam = appleCommand(listOf("plutil", "-extract", "TeamIdentifier.0", "raw", "-o", "-", decoded.absolutePath)).trim()
                val appId = appleCommand(listOf("plutil", "-extract", "Entitlements.application-identifier", "raw", "-o", "-", decoded.absolutePath)).trim()
                val fullId = "$team.${applicationId.get()}"
                val validId = appId == fullId || appId.endsWith(".*") && fullId.startsWith(appId.dropLast(1))
                check(profileTeam == team && validId) { "Provisioning profile does not match the configured team and bundle identifier" }
                profile.copyTo(File(stage, "embedded.mobileprovision"), overwrite = true)
                entitlements = File(temporaryDir, "entitlements.plist")
                appleCommand(listOf("plutil", "-extract", "Entitlements", "xml1", "-o", entitlements.absolutePath, decoded.absolutePath))
                appleCommand(listOf("plutil", "-replace", "application-identifier", "-string", fullId, entitlements.absolutePath))
            }
            File(stage, "Contents/Frameworks").listFiles()?.filter { it.isFile && it.extension == "dylib" }?.forEach { library ->
                appleCommand(listOf("codesign", "--force", "--sign", signer, "--timestamp=none", library.absolutePath))
            }
            val command = mutableListOf("codesign", "--force", "--sign", signer, "--timestamp=none")
            entitlements?.let { command.addAll(listOf("--entitlements", it.absolutePath)) }
            command.add(stage.absolutePath); appleCommand(command)
            appleCommand(listOf("codesign", "--verify", "--strict", "--verbose=2", stage.absolutePath))
            if (iosDevice.get()) {
                val details = appleCommand(listOf("codesign", "-dv", "--verbose=4", stage.absolutePath))
                check(details.lineSequence().any { it.trim() == "TeamIdentifier=${developmentTeam.get()}" }) { "Signing identity does not match iosDevelopmentTeam" }
            }
            replaceAppleBundle(stage, signedBundle.get().asFile)
        } finally { stage.deleteRecursively() }
    }
}

/** Adds SDK-generated UIKit entrypoints. Build and signing require macOS with Xcode. */
public class NativeKitApplePlugin : Plugin<Project> {
    override fun apply(project: Project): Unit = with(project) {
        pluginManager.apply(NativeKitBasePlugin::class.java)
        val extension = extensions.getByType(NativeKitApplicationExtension::class.java)
        val kotlin = extensions.getByType(KotlinMultiplatformExtension::class.java)
        val version = nativeKitVersion()
        val manifest = Properties().apply { NativeKitApplePlugin::class.java.getResourceAsStream("/nativekit-runtime.properties")!!.use(::load) }
        val tools = appleToolchain(project)
        val generated = tasks.register("generateNativeKitIOSLauncher", GenerateAppleLauncher::class.java) {
            it.applicationFactory.set(extension.applicationFactory); it.applicationId.set(extension.applicationId); it.label.set(extension.label)
            it.versionName.set(extension.versionName); it.versionCode.set(extension.versionCode); it.minimumVersion.set(extension.iosMinimumVersion)
            it.camera.set(extension.camera); it.microphone.set(extension.microphone)
            it.cameraUsageDescription.set(extension.cameraUsageDescription); it.microphoneUsageDescription.set(extension.microphoneUsageDescription)
            it.directory.set(layout.buildDirectory.dir("generated/nativekit/ios-launcher"))
        }
        val fonts = configurations.create("nativeKitAppleFonts") { it.isCanBeConsumed = false; it.isTransitive = false }
        dependencies.add(fonts.name, "com.github.timscriptov.nativekit:text:$version:resources@jar")
        listOf("iosArm64", "iosSimulatorArm64").forEach { name ->
            val device = name == "iosArm64"
            val target = if (device) kotlin.iosArm64() else kotlin.iosSimulatorArm64()
            val capital = name.replaceFirstChar(Char::uppercaseChar)
            val main = target.compilations.getByName("main")
            main.defaultSourceSet.kotlin.srcDir(generated.flatMap { it.directory })
            val runtime = configurations.create("nativeKitAppleRuntime$capital") { it.isCanBeConsumed = false; it.isTransitive = false }
            dependencies.add(runtime.name, "com.github.timscriptov.nativekit:runtime-${name.lowercase()}:$version@zip")
            val resourcesDirectory = layout.buildDirectory.dir("generated/nativekit/apple-resources/$name")
            val resources = tasks.register("prepareNativeKitAppleResources$capital", PrepareAppleResources::class.java) {
                it.dependsOn(tools)
                it.runtime.set(layout.file(provider { runtime.singleFile })); it.fonts.set(layout.file(provider { fonts.singleFile }))
                it.sha256.set(manifest.getProperty("$name.sha256"))
                it.directory.set(resourcesDirectory)
                it.doFirst {
                    val selected = configurations.getByName(main.compileDependencyConfigurationName).incoming.resolutionResult.allComponents
                        .mapNotNull { component -> component.id as? ModuleComponentIdentifier }
                        .filter { component -> component.group == "com.github.timscriptov.nativekit" }
                    check(selected.all { component -> component.version == version }) { "NativeKit Apple plugin and SDK libraries must use the same release ($version)" }
                }
            }
            target.binaries.executable {
                baseName = "nativekit-app"; entryPoint = "com.mcal.nativekit.launcher.main"
                val binary = this
                project.afterEvaluate {
                    val minimum = extension.iosMinimumVersion.get(); validateAppleMinimum(minimum, true)
                    binary.freeCompilerArgs += "-Xoverride-konan-properties=minVersion.ios=$minimum"
                }
                val archive = resources.flatMap { it.directory.file("lib/libnativekit_runtime.a") }
                // KGP queries compiler arguments during configuration, before staging may execute.
                val archivePath = resourcesDirectory.map { it.file("lib/libnativekit_runtime.a") }
                listOf("UIKit", "Foundation", "QuartzCore", "CoreGraphics", "Metal", "CoreVideo", "CoreMedia", "AVFoundation", "AudioToolbox", "CoreAudio", "Security", "UserNotifications", "MobileCoreServices").forEach { linkerOpts("-framework", it) }
                linkerOpts("-weak_framework", "UniformTypeIdentifiers")
                linkTaskProvider.configure { link ->
                    link.dependsOn(tools, resources, generated)
                    link.inputs.file(archive).withPropertyName("nativeKitIOSRuntime").withPathSensitivity(PathSensitivity.NONE)
                    link.toolOptions.freeCompilerArgs.addAll(archivePath.map { iosRuntimeCompilerArguments(it.asFile) })
                }
                val variant = buildType.name.lowercase().replaceFirstChar(Char::uppercaseChar)
                val unsigned = tasks.register("assembleNativeKit${capital}${variant}Unsigned", AssembleAppleBundle::class.java) {
                    it.dependsOn(linkTaskProvider, resources, generated, tools)
                    it.executable.set(layout.file(provider { outputFile })); it.plist.set(generated.flatMap { task -> task.directory.file("Info.plist") })
                    it.resources.set(resources.flatMap { task -> task.directory }); it.ios.set(true)
                    it.bundle.set(layout.buildDirectory.dir("install/$name/${buildType.name.lowercase()}/NativeKit.app"))
                }
                tasks.register("signNativeKit${capital}${variant}", SignAppleBundle::class.java) {
                    it.dependsOn(unsigned, tools); it.unsignedBundle.set(unsigned.flatMap { task -> task.bundle })
                    it.identity.set(extension.appleSigningIdentity); it.iosDevice.set(device); it.applicationId.set(extension.applicationId)
                    it.developmentTeam.set(extension.iosDevelopmentTeam); it.provisioningProfile.set(extension.iosProvisioningProfile)
                    it.signedBundle.set(layout.buildDirectory.dir("signed/$name/${buildType.name.lowercase()}/NativeKit.app"))
                }
            }
        }
        kotlin.applyDefaultHierarchyTemplate()
    }
}
