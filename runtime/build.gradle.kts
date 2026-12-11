import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import org.gradle.api.publish.maven.MavenPublication

plugins { base; `maven-publish` }

apply(from = "sdl-macos.gradle.kts")
apply(from = "native-build.gradle.kts")

@CacheableTask
abstract class FetchRuntimeArchive : DefaultTask() {
    @get:Input abstract val downloadUrl: Property<String>
    @get:Input abstract val expectedSha256: Property<String>
    @get:OutputFile abstract val archive: RegularFileProperty

    private fun checksum(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    init {
        outputs.upToDateWhen {
            archive.get().asFile.let { it.isFile && checksum(it) == expectedSha256.get() }
        }
    }

    @TaskAction
    fun download() {
        val destination = archive.get().asFile
        if (destination.isFile && checksum(destination) == expectedSha256.get()) return
        destination.parentFile.mkdirs()
        val temporary = File(destination.parentFile, destination.name + ".download")
        val uri = URI.create(downloadUrl.get())
        check(uri.scheme == "https") { "Native runtime archives require HTTPS" }
        val connection = uri.toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 30_000
        connection.readTimeout = 60_000
        try {
            check(connection.responseCode == 200) { "Runtime download returned HTTP ${connection.responseCode}" }
            check(connection.url.protocol == "https") { "Runtime download redirected outside HTTPS" }
            connection.inputStream.buffered().use { input ->
                temporary.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        check(total <= 512L * 1024 * 1024) { "Native runtime archive is too large" }
                        output.write(buffer, 0, count)
                    }
                }
            }
            check(checksum(temporary) == expectedSha256.get()) { "Native runtime archive checksum does not match" }
            Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            connection.disconnect()
            temporary.delete()
        }
    }
}

val manifest = Properties().apply { file("native-artifacts.properties").inputStream().use(::load) }
val release = requireNotNull(manifest.getProperty("release"))
require(release.matches(Regex("[A-Za-z0-9._-]+")))
val requested = providers.gradleProperty("devTarget").orElse("linuxX64").get().split(',').map(String::trim).toSet()
val nativeTargets = listOf("linuxX64", "linuxArm64", "androidNativeArm64", "androidNativeX64",
    "iosArm64", "iosSimulatorArm64", "macosArm64", "macosX64", "mingwX64")
val targets = if ("all" in requested) nativeTargets else nativeTargets.filter { it in requested }

if ("mingwX64" in targets) {
    val sdl = tasks.register<FetchRuntimeArchive>("fetchWindowsSdlRuntime") {
        downloadUrl.set(manifest.getProperty("desktopSdl.mingwX64.url"))
        expectedSha256.set(manifest.getProperty("desktopSdl.mingwX64.sha256"))
        archive.set(layout.buildDirectory.file("downloads/${manifest.getProperty("desktopSdl.mingwX64.archive")}"))
    }
    publishing.publications.create<MavenPublication>("sdl2MingwX64") {
        artifactId = "runtime-sdl2-mingwx64"
        artifact(sdl.flatMap { it.archive }) { extension = "zip"; builtBy(sdl) }
        pom {
            name.set("SDL2 runtime for NativeKit Windows")
            description.set("Unmodified official Win64 SDL2 distribution with its upstream notice")
        }
    }
}

targets.filter { it == "linuxX64" || it == "linuxArm64" || it == "mingwX64" }.forEach { target ->
    tasks.register<FetchRuntimeArchive>("fetch${target.replaceFirstChar(Char::uppercaseChar)}SdlInterop") {
        val name = manifest.getProperty("sdlInterop.$target.archive")
        val componentRelease = manifest.getProperty("sdlInterop.$target.release", manifest.getProperty("sdlInterop.release"))
        require(componentRelease.matches(Regex("[A-Za-z0-9._-]+")))
        downloadUrl.set("https://github.com/timscriptov/nativekit/releases/download/$componentRelease/$name")
        expectedSha256.set(manifest.getProperty("sdlInterop.$target.sha256"))
        archive.set(layout.buildDirectory.file("downloads/$name"))
    }
}

targets.forEach { target ->
    val name = requireNotNull(manifest.getProperty("$target.archive")) { "Missing native runtime archive for $target" }
    val sha256 = requireNotNull(manifest.getProperty("$target.sha256")) { "Missing native runtime checksum for $target" }
    require(name.matches(Regex("[A-Za-z0-9._-]+\\.zip")))
    require(sha256.matches(Regex("[a-f0-9]{64}")))
    val archive = tasks.register<FetchRuntimeArchive>("fetch${target.replaceFirstChar(Char::uppercaseChar)}Runtime") {
        downloadUrl.set("https://github.com/timscriptov/nativekit/releases/download/$release/$name")
        expectedSha256.set(sha256)
        this.archive.set(layout.buildDirectory.file("downloads/$name"))
    }
    publishing.publications.create<MavenPublication>(target) {
        artifactId = "runtime-${target.lowercase()}"
        if (providers.gradleProperty("nativekit.buildRuntimeFromSource").orNull == "true") {
            artifact(tasks.named("package${target.replaceFirstChar(Char::uppercaseChar)}Runtime")) { extension = "zip" }
        } else {
            artifact(archive.flatMap { it.archive }) { extension = "zip"; builtBy(archive) }
        }
        pom {
            this.name.set("NativeKit runtime for $target")
            description.set("Rust/wgpu renderer, text engine, QR and ZIP codecs, native ABI 1, for $target")
        }
    }
}

// Device capture is independently versioned from the graphics/text runtime.
targets.filter { it.startsWith("androidNative") }.forEach { target ->
    val componentRelease = requireNotNull(manifest.getProperty("capture.release"))
    val name = requireNotNull(manifest.getProperty("capture.$target.archive"))
    val sha256 = requireNotNull(manifest.getProperty("capture.$target.sha256"))
    require(componentRelease.matches(Regex("[A-Za-z0-9._-]+")))
    require(name.matches(Regex("[A-Za-z0-9._-]+\\.zip")))
    require(sha256.matches(Regex("[a-f0-9]{64}")))
    val archive = tasks.register<FetchRuntimeArchive>("fetch${target.replaceFirstChar(Char::uppercaseChar)}CaptureRuntime") {
        downloadUrl.set("https://github.com/timscriptov/nativekit/releases/download/$componentRelease/$name")
        expectedSha256.set(sha256)
        this.archive.set(layout.buildDirectory.file("downloads/$name"))
    }
    publishing.publications.create<MavenPublication>("capture${target.replaceFirstChar(Char::uppercaseChar)}") {
        artifactId = "capture-runtime-${target.lowercase()}"
        artifact(archive.flatMap { it.archive }) { extension = "zip"; builtBy(archive) }
        pom {
            this.name.set("NativeKit capture runtime for $target")
            description.set("Native Android Camera2, JPEG, AAC and H.264/MP4 capture, ABI 1, for $target")
        }
    }
}

// Browser engines have separate archives and may use independent release tags.
// Keep providers lazy: Kotlin compilation does not need downloaded runtime assets.
fun wasmAsset(component: String, key: String, pattern: Regex): Provider<String> = providers.provider {
    val value = requireNotNull(manifest.getProperty("$component.$key")) {
        "$component $key is not published for this source revision"
    }
    require(value.matches(pattern)) { "Invalid $component $key" }
    value
}

fun registerWasmRuntime(prefix: String, component: String) {
    val name = wasmAsset(component, "archive", Regex("[A-Za-z0-9._-]+\\.zip"))
    val componentRelease = providers.provider {
        manifest.getProperty("$component.release", release).also {
            require(it.matches(Regex("[A-Za-z0-9._-]+"))) { "Invalid $component release" }
        }
    }
    tasks.register<FetchRuntimeArchive>("fetch${prefix}WasmRuntime") {
        downloadUrl.set(name.zip(componentRelease) { archive, tag ->
            "https://github.com/timscriptov/nativekit/releases/download/$tag/$archive"
        })
        expectedSha256.set(wasmAsset(component, "sha256", Regex("[a-f0-9]{64}")))
        archive.set(layout.buildDirectory.file(name.map { "downloads/$it" }))
    }
}

registerWasmRuntime("Qr", "qrWasm")
registerWasmRuntime("Zip", "zipWasm")
registerWasmRuntime("Text", "textWasm")
registerWasmRuntime("Renderer", "rendererWasm")
