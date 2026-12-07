import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import org.gradle.api.publish.maven.MavenPublication

plugins { base; `maven-publish` }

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
        artifact(archive.flatMap { it.archive }) { extension = "zip"; builtBy(archive) }
        pom {
            this.name.set("NativeKit runtime for $target")
            description.set("Rust/wgpu renderer, text engine, QR and ZIP codecs, native ABI 1, for $target")
        }
    }
}

// QR's browser binary is packaged separately from platform-specific native ZIPs.
// Providers stay lazy so Kotlin compilation does not need released runtime assets.
fun qrAsset(key: String, pattern: Regex): Provider<String> = providers.provider {
    val value = requireNotNull(manifest.getProperty("qrWasm.$key")) {
        "QR Wasm assets are not published for this source revision"
    }
    require(value.matches(pattern)) { "Invalid QR Wasm $key" }
    value
}
val qrWasmName = qrAsset("archive", Regex("[A-Za-z0-9._-]+\\.zip"))
tasks.register<FetchRuntimeArchive>("fetchQrWasmRuntime") {
    downloadUrl.set(qrWasmName.map { "https://github.com/timscriptov/nativekit/releases/download/$release/$it" })
    expectedSha256.set(qrAsset("sha256", Regex("[a-f0-9]{64}")))
    archive.set(layout.buildDirectory.file(qrWasmName.map { "downloads/$it" }))
}

fun zipAsset(key: String, pattern: Regex): Provider<String> = providers.provider {
    val value = requireNotNull(manifest.getProperty("zipWasm.$key")) {
        "ZIP Wasm assets are not published for this source revision"
    }
    require(value.matches(pattern)) { "Invalid ZIP Wasm $key" }
    value
}
val zipWasmName = zipAsset("archive", Regex("[A-Za-z0-9._-]+\\.zip"))
tasks.register<FetchRuntimeArchive>("fetchZipWasmRuntime") {
    downloadUrl.set(zipWasmName.map { "https://github.com/timscriptov/nativekit/releases/download/$release/$it" })
    expectedSha256.set(zipAsset("sha256", Regex("[a-f0-9]{64}")))
    archive.set(layout.buildDirectory.file(zipWasmName.map { "downloads/$it" }))
}

fun textAsset(key: String, pattern: Regex): Provider<String> = providers.provider {
    val value = requireNotNull(manifest.getProperty("textWasm.$key")) {
        "Text Wasm assets are not published for this source revision"
    }
    require(value.matches(pattern)) { "Invalid text Wasm $key" }
    value
}
val textWasmName = textAsset("archive", Regex("[A-Za-z0-9._-]+\\.zip"))
val textWasmRelease = textAsset("release", Regex("[A-Za-z0-9._-]+"))
tasks.register<FetchRuntimeArchive>("fetchTextWasmRuntime") {
    downloadUrl.set(textWasmName.zip(textWasmRelease) { name, version ->
        "https://github.com/timscriptov/nativekit/releases/download/$version/$name"
    })
    expectedSha256.set(textAsset("sha256", Regex("[a-f0-9]{64}")))
    archive.set(layout.buildDirectory.file(textWasmName.map { "downloads/$it" }))
}
