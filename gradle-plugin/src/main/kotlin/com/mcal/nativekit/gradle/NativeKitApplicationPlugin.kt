package com.mcal.nativekit.gradle

import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import org.gradle.api.*
import org.gradle.api.file.*
import org.gradle.api.provider.*
import org.gradle.api.tasks.*
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.NativeBuildType
import java.io.File
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile
import groovy.json.JsonSlurper

public abstract class NativeKitApplicationExtension {
    /** A public commonMain class with a no-argument constructor, implementing NativeKitApplication. */
    public abstract val applicationFactory: Property<String>
    public abstract val applicationId: Property<String>
    public abstract val label: Property<String>
    public abstract val versionName: Property<String>
    public abstract val versionCode: Property<Int>
    public abstract val androidAbis: SetProperty<String>
    /** Declares access; the OS prompt occurs only when application code uses capture. */
    public abstract val camera: Property<Boolean>
    public abstract val microphone: Property<Boolean>
    /** Declares notification access; the SDK requests permission only when explicitly used. */
    public abstract val notifications: Property<Boolean>
    public abstract val windowWidth: Property<Int>
    public abstract val windowHeight: Property<Int>
    public abstract val desktopBackend: Property<String>
    public abstract val desktopSoftware: Property<Boolean>
    public abstract val cameraUsageDescription: Property<String>
    public abstract val microphoneUsageDescription: Property<String>
    public abstract val appleSigningIdentity: Property<String>
    public abstract val iosDevelopmentTeam: Property<String>
    public abstract val iosProvisioningProfile: RegularFileProperty
    public abstract val iosMinimumVersion: Property<String>
    public abstract val macosMinimumVersion: Property<String>
    public abstract val macosSdlArchive: RegularFileProperty
    public abstract val macosSdlSha256: Property<String>
    /** Package the platform WebView helper on platforms that support it. */
    public abstract val webView: Property<Boolean>
    /** Select SDL (default) or the optional GTK desktop host on Linux. */
    public abstract val linuxHost: Property<String>
}

internal val androidHostSources = listOf("NativeKitActivity", "NativeKitEditSession",
    "NativeKitPermissionQueue", "NativeKitCapturePermissions", "NativeKitDocumentPicker", "NativeKitAudioFocus", "NativeKitAccessibility")
internal fun validatedLauncherId(id: String): String {
    val reserved = setOf("CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$") + (1..9).flatMap { listOf("COM$it", "LPT$it") }
    require(id.length in 1..128 && id.matches(Regex("[A-Za-z][A-Za-z0-9._-]*")) &&
        !id.endsWith('.') && id.substringBefore('.').uppercase() !in reserved) { "Invalid NativeKit applicationId" }
    return id
}

internal fun nativeKitVersion(): String = Properties().apply {
    NativeKitApplicationPlugin::class.java.getResourceAsStream("/nativekit-version.properties")!!.use(::load)
}.getProperty("version")

/** Shared configuration, applied once even when several platform launchers are enabled. */
public class NativeKitBasePlugin : Plugin<Project> {
    override fun apply(project: Project): Unit = with(project) {
        pluginManager.apply("org.jetbrains.kotlin.multiplatform")
        pluginManager.apply(NativeKitUiCompilerPlugin::class.java)
        val extension = extensions.create("nativekit", NativeKitApplicationExtension::class.java)
        extension.applicationId.convention("com.example.nativekit")
        extension.label.convention("NativeKit")
        extension.versionName.convention("1.0")
        extension.versionCode.convention(1)
        extension.androidAbis.convention(setOf("arm64-v8a", "x86_64"))
        extension.camera.convention(false)
        extension.microphone.convention(false)
        extension.notifications.convention(false)
        extension.windowWidth.convention(1080)
        extension.windowHeight.convention(720)
        extension.desktopBackend.convention("Auto")
        extension.desktopSoftware.convention(false)
        extension.cameraUsageDescription.convention("Camera access is used to capture photos and video.")
        extension.microphoneUsageDescription.convention("Microphone access is used to record audio.")
        extension.iosMinimumVersion.convention("13.0")
        extension.macosMinimumVersion.convention("11.0")
        extension.webView.convention(false)
        extension.linuxHost.convention(extension.webView.map { if (it) "gtk" else "sdl" })
        extensions.getByType(KotlinMultiplatformExtension::class.java)
            .sourceSets.getByName("commonMain").dependencies {
                api("com.github.timscriptov.nativekit:platform:${nativeKitVersion()}")
            }
    }
}

@CacheableTask
public abstract class GenerateAndroidLauncher : DefaultTask() {
    @get:Input public abstract val applicationFactory: Property<String>
    @get:Input public abstract val applicationId: Property<String>
    @get:Input public abstract val label: Property<String>
    @get:Input public abstract val camera: Property<Boolean>
    @get:Input public abstract val microphone: Property<Boolean>
    @get:Input public abstract val notifications: Property<Boolean>
    @get:OutputDirectory public abstract val directory: DirectoryProperty

    init { applicationId.convention("com.example.nativekit"); camera.convention(false); microphone.convention(false); notifications.convention(false) }

    @TaskAction public fun generate() {
        val factory = applicationFactory.get()
        val id = validatedLauncherId(applicationId.get())
        require(id.matches(Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+"))) { "Invalid Android applicationId" }
        require(factory.matches(Regex("[A-Za-z_][A-Za-z_0-9]*(\\.[A-Za-z_][A-Za-z_0-9]*)+"))) {
            "nativekit.applicationFactory must be the qualified name of a commonMain application class"
        }
        val root = directory.get().asFile
        root.mkdirs()
        File(root, "kotlin/NativeKitAndroidEntry.kt").apply {
            parentFile.mkdirs()
            writeText("""
                @file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)
                package com.mcal.nativekit.launcher
                import kotlinx.cinterop.*
                import platform.posix.size_t
                import com.mcal.platform.withIdentity
                @CName("ANativeActivity_onCreate")
                fun nativeKitOnCreate(activity: COpaquePointer?, state: COpaquePointer?, size: size_t) {
                    if (activity == null) return
                    try {
                        com.mcal.platform.android.NativeKitAndroid.start(activity, $factory().withIdentity(com.mcal.platform.ApplicationIdentity("$id", "public")))
                    } catch (error: Throwable) {
                        platform.android.__android_log_write(platform.android.ANDROID_LOG_ERROR.toInt(), "NativeKit", error.stackTraceToString())
                        platform.android.ANativeActivity_finish(activity.reinterpret())
                    }
                }
            """.trimIndent() + "\n")
        }
        for (name in androidHostSources) {
            val resource = "/nativekit/android/com/mcal/nativekit/launcher/$name.java"
            val source = checkNotNull(GenerateAndroidLauncher::class.java.getResourceAsStream(resource)) { "Missing NativeKit Android system host" }
                .use { it.reader(Charsets.UTF_8).readText() }
            File(root, "java/com/mcal/nativekit/launcher/$name.java").apply {
                parentFile.mkdirs(); writeText(source)
            }
        }
        val webViewPath = "com/mcal/nativekit/webview/NativeKitWebView.java"
        val webViewSource = checkNotNull(GenerateAndroidLauncher::class.java.getResourceAsStream("/nativekit/android/$webViewPath")) {
            "Missing NativeKit Android WebView host"
        }.use { it.reader(Charsets.UTF_8).readText() }
        File(root, "java/$webViewPath").apply { parentFile.mkdirs(); writeText(webViewSource) }
        val storagePath = "com/mcal/storage/NativeKitSecrets.java"
        val storageSource = checkNotNull(GenerateAndroidLauncher::class.java.getResourceAsStream("/nativekit/android/$storagePath")) {
            "Missing NativeKit Android secure storage host"
        }.use { it.reader(Charsets.UTF_8).readText() }
        File(root, "java/$storagePath").apply { parentFile.mkdirs(); writeText(storageSource) }
        val storageRules = checkNotNull(GenerateAndroidLauncher::class.java.getResourceAsStream("/nativekit/android-storage/META-INF/proguard/nativekit-storage.pro")) {
            "Missing NativeKit Android secure storage JNI keep rules"
        }.use { it.reader(Charsets.UTF_8).readText() }
        File(root, "nativekit-android.pro").writeText("""
            # Called through JNI from the native application library.
            -keep class com.mcal.nativekit.launcher.NativeKitActivity { *; }
            -keep class com.mcal.nativekit.webview.NativeKitWebView { *; }
        """.trimIndent() + "\n" + storageRules.trimEnd() + "\n")
        val escaped = label.get().replace("&", "&amp;").replace("<", "&lt;")
            .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
        val permissions = buildString {
            if (camera.get()) append("""
                <uses-permission android:name="android.permission.CAMERA" />
                <uses-feature android:name="android.hardware.camera" android:required="false" />
                <uses-feature android:name="android.hardware.camera.autofocus" android:required="false" />
            """.trimIndent())
            if (microphone.get()) append("""

                <uses-permission android:name="android.permission.RECORD_AUDIO" />
                <uses-feature android:name="android.hardware.microphone" android:required="false" />
            """.trimIndent())
            if (notifications.get()) append("\n<uses-permission android:name=\"android.permission.POST_NOTIFICATIONS\" />")
        }
        File(root, "AndroidManifest.xml").writeText("""
            <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                <uses-permission android:name="android.permission.INTERNET" />
                $permissions
                <uses-feature android:glEsVersion="0x00030000" android:required="false" />
                <application android:label="$escaped" android:hasCode="true" android:allowBackup="false"
                    android:theme="@android:style/Theme.Material.NoActionBar">
                    <activity android:name="com.mcal.nativekit.launcher.NativeKitActivity" android:exported="true"
                        android:configChanges="orientation|screenSize|keyboardHidden|keyboard|navigation|density|uiMode"
                        android:enableOnBackInvokedCallback="false">
                        <meta-data android:name="android.app.lib_name" android:value="nativekit_app" />
                        <intent-filter>
                            <action android:name="android.intent.action.MAIN" />
                            <category android:name="android.intent.category.LAUNCHER" />
                        </intent-filter>
                    </activity>
                </application>
            </manifest>
        """.trimIndent() + "\n")
    }
}

@CacheableTask
public abstract class PrepareAndroidRuntime : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE) public abstract val archive: RegularFileProperty
    @get:Input public abstract val sha256: Property<String>
    @get:Input public abstract val abi: Property<String>
    @get:Input public abstract val component: Property<String>
    @get:Input public abstract val webViewRequested: Property<Boolean>
    @get:OutputDirectory public abstract val directory: DirectoryProperty

    init { component.convention("runtime"); webViewRequested.convention(false) }

    @TaskAction public fun unpack() {
        require(component.get() in setOf("runtime", "capture")) { "Invalid NativeKit runtime component" }
        require(abi.get() in setOf("arm64-v8a", "x86_64")) { "Invalid NativeKit Android ABI" }
        val libraryName = "libnativekit_${component.get()}.so"
        val noticePath = if (component.get() == "runtime") "" else "/${component.get()}"
        val digest = MessageDigest.getInstance("SHA-256")
        archive.get().asFile.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        check(digest.digest().joinToString("") { "%02x".format(it) } == sha256.get()) { "NativeKit runtime checksum mismatch" }
        val output = directory.get().asFile
        output.deleteRecursively(); output.mkdirs()
        var library = false
        ZipFile(archive.get().asFile).use { zip ->
            val entries=zip.entries().asSequence().filterNot { it.isDirectory }.toList()
            check(entries.map{it.name.lowercase()}.distinct().size==entries.size) { "Duplicate runtime archive entry" }
            zip.entries().asSequence().filterNot { it.isDirectory }.forEach { entry ->
                val destination = when {
                    entry.name == "lib/$libraryName" -> File(output, "jni/${abi.get()}/$libraryName").also { library = true }
                    entry.name.startsWith("licenses/") || entry.name in setOf("LICENSE.txt", "runtime.properties") ->
                        File(output, "assets/licenses/nativekit/${abi.get()}$noticePath/${entry.name}")
                    else -> return@forEach
                }
                check(destination.toPath().normalize().startsWith(output.toPath())) { "Invalid runtime archive path" }
                destination.parentFile.mkdirs()
                zip.getInputStream(entry).use { input -> destination.outputStream().use { input.copyTo(it) } }
            }
            if(component.get()=="runtime" && library) {
                val arch=if(abi.get()=="arm64-v8a")"aarch64" else "x86_64"
                val runtime=File(output,"jni/${abi.get()}/$libraryName")
                checkWebViewBinary(runtime,arch,false,true)
                val needed=androidElfDependencies(runtime)
                val cppEntry=entries.singleOrNull { it.name=="lib/libc++_shared.so" }
                val cppRequired="libc++_shared.so" in needed
                check(cppRequired==(cppEntry!=null)) { "Runtime C++ dependency and packaged library differ" }
                if(cppRequired) {
                    fun bytes(name:String,maximum:Int):ByteArray {
                        val entry=entries.singleOrNull{it.name==name} ?: error("Runtime archive missing $name")
                        return zip.getInputStream(entry).use{it.readNBytes(maximum+1)}.also{check(it.isNotEmpty() && it.size<=maximum){"Invalid runtime archive entry $name"}}
                    }
                    fun metadata(name:String):Map<*,*> = JsonSlurper().parseText(bytes(name,16*1024*1024).toString(Charsets.UTF_8)) as? Map<*,*> ?: error("Invalid runtime metadata $name")
                    val build=metadata("licenses/build.json")
                    val target=if(abi.get()=="arm64-v8a")"androidNativeArm64" else "androidNativeX64"
                    check(build["target"]==target){"Runtime C++ ABI metadata mismatch"}
                    val validation=metadata("licenses/validation.json")
                    val dependencies=(validation["dependencies"] as? List<*>)?.map{it as? String ?: error("Invalid runtime dependency metadata")}?.toSet()
                    check(dependencies==needed){"Runtime dependency metadata differs from ELF"}
                    val version=Properties().apply{(build["ndkVersion"] as? String ?: error("Missing producer NDK version")).reader().use(::load)}.getProperty("Pkg.Revision")?.trim()
                    check(!version.isNullOrBlank()){ "Missing producer NDK revision" }
                    val records=metadata("licenses/package.json")["files"] as? Map<*,*> ?: error("Missing runtime package hashes")
                    fun verify(name:String,data:ByteArray) {
                        val expected=records[name] as? String ?: error("Missing runtime package hash: $name")
                        val hash=MessageDigest.getInstance("SHA-256").digest(data).joinToString(""){"%02x".format(it)}
                        check(expected==hash){"Runtime package entry checksum mismatch: $name"}
                    }
                    val cpp=bytes("lib/libc++_shared.so",128*1024*1024);val notice=bytes("licenses/NDK-NOTICE.txt",16*1024*1024)
                    verify("lib/libc++_shared.so",cpp);verify("licenses/NDK-NOTICE.txt",notice)
                    val candidate=File(output,"cpp/${abi.get()}").apply{mkdirs()}
                    val cppFile=File(candidate,"libc++_shared.so").apply{writeBytes(cpp)}
                    File(candidate,"NDK-NOTICE.txt").writeBytes(notice);File(candidate,"revision.txt").writeText(version)
                    checkWebViewBinary(cppFile,arch,false,true)
                    if(!webViewRequested.get())cppFile.copyTo(File(output,"jni/${abi.get()}/libc++_shared.so"))
                }
            }
        }
        check(library) { "Android runtime archive contains no NativeKit shared library" }
    }
}

/** Supplies the launcher and OS integration; applications provide only their commonMain screen. */
public class NativeKitApplicationPlugin : Plugin<Project> {
    override fun apply(project: Project) = with(project) {
        pluginManager.apply(NativeKitBasePlugin::class.java)
        pluginManager.apply("com.android.application")
        val version = nativeKitVersion()
        val manifest = Properties().apply {
            NativeKitApplicationPlugin::class.java.getResourceAsStream("/nativekit-runtime.properties")!!.use(::load)
        }
        val extension = extensions.getByType(NativeKitApplicationExtension::class.java)
        val launcher = tasks.register("generateNativeKitAndroidLauncher", GenerateAndroidLauncher::class.java) {
            it.applicationFactory.set(extension.applicationFactory)
            it.applicationId.set(extension.applicationId)
            it.label.set(extension.label)
            it.camera.set(extension.camera)
            it.microphone.set(extension.microphone)
            it.notifications.set(extension.notifications)
            it.directory.set(layout.buildDirectory.dir("generated/nativekit/launcher"))
        }
        val kotlin = extensions.getByType(KotlinMultiplatformExtension::class.java)
        val targets = mapOf("arm64-v8a" to kotlin.androidNativeArm64(), "x86_64" to kotlin.androidNativeX64())
        kotlin.applyDefaultHierarchyTemplate()
        targets.values.forEach { target ->
            target.compilations.getByName("main").defaultSourceSet.kotlin.srcDir(launcher.flatMap { it.directory.dir("kotlin") })
            target.binaries.sharedLib {
                baseName = "nativekit_app"
                linkerOpts("-Wl,-z,max-page-size=16384")
            }
        }
        val android = extensions.getByType(ApplicationExtension::class.java)
        android.compileSdk = 36
        android.ndkVersion = "28.2.13676358"
        android.namespace = "com.example.nativekit"
        android.buildFeatures.buildConfig = false
        android.sourceSets.getByName("main").manifest.srcFile(launcher.flatMap { it.directory.file("AndroidManifest.xml") })
        android.sourceSets.getByName("main").java.srcDir(launcher.flatMap { it.directory.dir("java") })
        android.buildTypes.configureEach {
            it.proguardFiles(launcher.flatMap { generated -> generated.directory.file("nativekit-android.pro") })
        }
        val components = extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
        components.finalizeDsl {
            val appId = extension.applicationId.get()
            require(appId.matches(Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+"))) { "Invalid Android applicationId" }
            it.namespace = appId
            it.defaultConfig.applicationId = appId
            it.defaultConfig.minSdk = 26; it.defaultConfig.targetSdk = 36
            it.defaultConfig.versionName = extension.versionName.get()
            it.defaultConfig.versionCode = extension.versionCode.get()
            val abis = extension.androidAbis.get()
            require(abis.isNotEmpty() && abis.all { abi -> abi in targets }) { "NativeKit supports arm64-v8a and x86_64" }
            it.defaultConfig.ndk.abiFilters += abis
        }
        val fonts = configurations.create("nativeKitFonts") { it.isCanBeConsumed = false; it.isTransitive = false }
        dependencies.add(fonts.name, "com.github.timscriptov.nativekit:text:$version:resources@jar")
        val prepareFonts = tasks.register("prepareNativeKitFonts", Sync::class.java) {
            it.from(provider { zipTree(fonts.singleFile) })
            it.exclude("META-INF/**")
            it.into(layout.buildDirectory.dir("generated/nativekit/fonts"))
        }
        android.sourceSets.getByName("main").assets.srcDir(prepareFonts)
        val runtimeTasks = targets.flatMap { (abi, target) ->
            val capital = target.name.replaceFirstChar(Char::uppercaseChar)
            listOf("runtime", "capture").map { component ->
            val suffix = component.replaceFirstChar(Char::uppercaseChar)
            val runtime = configurations.create("nativeKit${capital}$suffix") { it.isCanBeConsumed = false; it.isTransitive = false }
            val artifact = if (component == "runtime") "runtime" else "capture-runtime"
            dependencies.add(runtime.name, "com.github.timscriptov.nativekit:$artifact-${target.name.lowercase()}:$version@zip")
            tasks.register("prepareNativeKit${capital}$suffix", PrepareAndroidRuntime::class.java) {
                it.archive.set(layout.file(provider { runtime.singleFile }))
                val key = if (component == "runtime") target.name else "$component.${target.name}"
                it.sha256.set(manifest.getProperty("$key.sha256"))
                it.abi.set(abi)
                it.component.set(component)
                it.webViewRequested.set(provider { component == "runtime" && extension.webView.get() && abi in extension.androidAbis.get() })
                it.directory.set(layout.buildDirectory.dir("generated/nativekit/$component/${target.name}"))
            }.also { task ->
                android.sourceSets.getByName("main").jniLibs.srcDir(task.flatMap { it.directory.dir("jni") })
                android.sourceSets.getByName("main").assets.srcDir(task.flatMap { it.directory.dir("assets") })
            }
            }
        }
        val webViewTasks = targets.map { (abi, target) ->
            val capital = target.name.replaceFirstChar(Char::uppercaseChar)
            val rootRuntime=tasks.named("prepareNativeKit${capital}Runtime",PrepareAndroidRuntime::class.java)
            val artifact = configurations.create("nativeKit${capital}WebView") { it.isCanBeConsumed = false; it.isTransitive = false }
            dependencies.add(artifact.name, "com.github.timscriptov.nativekit:runtime-webview-${target.name.lowercase()}:$version@zip")
            tasks.register("prepareNativeKit${capital}WebView", PrepareWebViewHelper::class.java) {
                it.dependsOn(rootRuntime)
                it.rootRuntime.set(rootRuntime.flatMap { task -> task.directory })
                val selected = provider { extension.webView.get() && abi in extension.androidAbis.get() }
                it.requested.set(selected)
                it.archives.from(provider {
                    if (selected.get()) {
                        checkNotNull(manifest.getProperty("webview.${target.name}.sha256")) { "Missing trusted WebView helper pin for ${target.name}; rebuild and publish a matching SDK artifact" }
                        listOf(artifact.singleFile)
                    } else emptyList<File>()
                })
                it.androidRuntimeFiles.from(provider {
                    if (selected.get()) {
                        checkNotNull(manifest.getProperty("webview.${target.name}.sha256")) { "Missing trusted WebView helper pin for ${target.name}; rebuild and publish a matching SDK artifact" }
                        androidWebViewNdkFiles(components.sdkComponents.ndkDirectory.get().asFile, abi)
                    } else emptyList<File>()
                })
                it.sha256.set(provider { if (selected.get()) checkNotNull(manifest.getProperty("webview.${target.name}.sha256")) { "Missing trusted WebView helper pin for ${target.name}; rebuild and publish a matching SDK artifact" } else "" })
                it.target.set(target.name); it.sdkVersion.set(version); it.androidAbi.set(abi)
                it.directory.set(layout.buildDirectory.dir("generated/nativekit/webview/${target.name}"))
            }.also { task ->
                android.sourceSets.getByName("main").jniLibs.srcDir(task.flatMap { it.directory.dir("jni") })
                android.sourceSets.getByName("main").assets.srcDir(task.flatMap { it.directory.dir("assets") })
            }
        }
        for (type in listOf(NativeBuildType.DEBUG, NativeBuildType.RELEASE)) {
            val name = type.name.lowercase().replaceFirstChar(Char::uppercaseChar)
            val libraries = tasks.register("prepareNativeKit${name}Libraries", Sync::class.java) { sync ->
                sync.into(layout.buildDirectory.dir("generated/nativekit/libraries/${type.name.lowercase()}"))
                targets.forEach { (abi, target) ->
                    val binary = target.binaries.getSharedLib(type)
                    sync.from(provider { if (abi in extension.androidAbis.get()) listOf(binary.outputFile) else emptyList<File>() }) {
                        it.into(abi)
                    }
                }
                sync.dependsOn(provider { targets.filterKeys { it in extension.androidAbis.get() }.values.map { it.binaries.getSharedLib(type).linkTaskProvider } })
            }
            android.sourceSets.getByName(type.name.lowercase()).jniLibs.srcDir(libraries)
            tasks.matching { it.name == "pre${name}Build" }.configureEach {
                it.dependsOn(launcher, prepareFonts, libraries, runtimeTasks, webViewTasks)
            }
        }
    }
}
