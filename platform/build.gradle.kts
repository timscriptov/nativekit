@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import org.jetbrains.kotlin.gradle.tasks.CInteropProcess

plugins { alias(libs.plugins.kotlin.multiplatform) }
val usePrebuiltSdlInterop = providers.gradleProperty("usePrebuiltSdlInterop").orNull == "true"
val sdkKotlinCompilerVersion = libs.versions.kotlin.get()
val sdlPins = Properties().apply { rootProject.file("runtime/native-artifacts.properties").inputStream().use(::load) }
kotlin {
    targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().matching {
        it.name == "linuxX64" || it.name == "linuxArm64"
    }.configureEach {
        val targetName = name
        val binding = compilations.getByName("main").cinterops.create("sdl2") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/sdl2.def"))
            includeDirs(project.file("src/nativeInterop/include"))
        }
        if (usePrebuiltSdlInterop) {
            evaluationDependsOn(":runtime")
            val fetch = rootProject.project(":runtime").tasks.named("fetch${targetName.replaceFirstChar(Char::uppercaseChar)}SdlInterop")
            val archive = providers.provider { fetch.get().outputs.files.singleFile }
            tasks.named<CInteropProcess>(binding.interopProcessingTaskName) {
                // Retain KGP's typed CInterop artifact/publication model, with the same
                // official compiler output. Only its generation action is replaced.
                produceUnpackagedKlib.set(true)
                dependsOn(fetch)
                inputs.file(archive).withPropertyName("pinnedSdlInterop").withPathSensitivity(PathSensitivity.NONE)
                inputs.property("sdlInteropCompiler", sdkKotlinCompilerVersion)
                for (key in listOf("source", "compiler", "abi", "header.sha256", "definition.sha256", "$targetName.sha256"))
                    inputs.property("sdlInterop.$key", sdlPins.getProperty("sdlInterop.$key"))
                actions.clear()
                doLast {
                    fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    val header = project.file("src/nativeInterop/include/nativekit_sdl2.h").readBytes()
                    val definition = project.file("src/nativeInterop/cinterop/sdl2.def").readBytes()
                    check(sha(header) == sdlPins.getProperty("sdlInterop.header.sha256") &&
                        sha(definition) == sdlPins.getProperty("sdlInterop.definition.sha256")) { "SDL ABI source changed; regenerate and pin its CInterop artifacts" }
                    check(sdkKotlinCompilerVersion == sdlPins.getProperty("sdlInterop.compiler")) { "SDL CInterop compiler pin must match the SDK compiler" }
                    val file = archive.get()
                    check(sha(file.readBytes()) == sdlPins.getProperty("sdlInterop.$targetName.sha256")) { "SDL CInterop archive checksum mismatch" }
                    val bytes = ZipFile(file).use { zip ->
                        val properties = Properties().apply { zip.getInputStream(checkNotNull(zip.getEntry("interop.properties"))).use(::load) }
                        check(properties.getProperty("source") == sdlPins.getProperty("sdlInterop.source"))
                        check(properties.getProperty("compiler") == sdkKotlinCompilerVersion && properties.getProperty("abi") == sdlPins.getProperty("sdlInterop.abi"))
                        check(properties.getProperty("target") == targetName && properties.getProperty("package") == "com.mcal.platform.sdl")
                        val nativeTarget = if (targetName == "linuxArm64") "linux_arm64" else "linux_x64"
                        check(properties.getProperty("native_target") == nativeTarget)
                        val actualHeader = zip.getInputStream(checkNotNull(zip.getEntry("include/nativekit_sdl2.h"))).use { it.readNBytes(1024 * 1024) }
                        check(actualHeader.contentEquals(header)) { "SDL CInterop header differs from the SDK source" }
                        val data = zip.getInputStream(checkNotNull(zip.getEntry("interop/platform-cinterop-sdl2.klib"))).use { it.readNBytes(8 * 1024 * 1024 + 1) }
                        check(data.size <= 8 * 1024 * 1024 && sha(data) == properties.getProperty("library.sha256"))
                        val manifest = ZipInputStream(ByteArrayInputStream(data)).use { stream ->
                            var found: Properties? = null
                            while (true) {
                                val entry = stream.nextEntry ?: break
                                if (entry.name == "default/manifest") {
                                    found = Properties().apply { load(ByteArrayInputStream(stream.readNBytes(64 * 1024))) }; break
                                }
                            }
                            checkNotNull(found) { "SDL CInterop KLIB manifest is missing" }
                        }
                        check(manifest.getProperty("compiler_version") == sdkKotlinCompilerVersion && manifest.getProperty("abi_version") == sdlPins.getProperty("sdlInterop.abi"))
                        check(manifest.getProperty("native_targets") == nativeTarget && manifest.getProperty("interop") == "true")
                        check(manifest.getProperty("package") == "com.mcal.platform.sdl" && manifest.getProperty("unique_name") == "com.github.timscriptov.nativekit:platform-cinterop-sdl2")
                        data
                    }
                    val output = outputFileProvider.get()
                    output.parentFile.mkdirs()
                    val temporary = output.resolveSibling(output.name + ".pinned.tmp")
                    try {
                        temporary.deleteRecursively(); temporary.mkdirs()
                        var total = 0
                        ZipInputStream(ByteArrayInputStream(bytes)).use { stream ->
                            while (true) {
                                val entry = stream.nextEntry ?: break
                                if (entry.isDirectory) continue
                                val path = entry.name
                                check(path.startsWith("default/") && !path.contains('\\') &&
                                    path.split('/').none { it.isEmpty() || it == "." || it == ".." }) { "Invalid SDL KLIB path" }
                                val data = stream.readNBytes(8 * 1024 * 1024 + 1)
                                total += data.size
                                check(data.size <= 8 * 1024 * 1024 && total <= 32 * 1024 * 1024) { "SDL KLIB exceeds its byte budget" }
                                val destination = temporary.resolve(path)
                                check(!destination.exists()) { "Duplicate SDL KLIB entry" }
                                destination.parentFile.mkdirs(); destination.writeBytes(data)
                            }
                        }
                        // Consumers of CInteropProcess retain KGP's default directory contract.
                        // This directory is a derived task output, with dependent compilers waiting.
                        if (output.exists()) check(output.deleteRecursively()) { "Cannot replace SDL KLIB output" }
                        Files.move(temporary.toPath(), output.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    } finally { temporary.deleteRecursively() }
                    logger.lifecycle("Using verified SDL CInterop for $targetName, Kotlin/Native $sdkKotlinCompilerVersion")
                }
            }
        }
    }
    sourceSets.getByName("commonMain").dependencies {
        api(project(":ui-renderer"))
        api(project(":lifecycle"))
        api(project(":io"))
        api(project(":capture"))
        api(libs.coroutines)
    }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
    if (providers.gradleProperty("linuxHostTests").orNull == "true" && targets.findByName("linuxX64") != null) {
        sourceSets.getByName("linuxX64Test").kotlin.srcDir("src/linuxHostTest/kotlin")
        val assets = layout.buildDirectory.dir("linux-test-assets")
        val prepareAssets = tasks.register<Sync>("prepareLinuxHostTestResources") {
            dependsOn(":runtime:fetchLinuxX64Runtime")
            into(assets)
            from(providers.provider { rootProject.project(":runtime").tasks.getByName("fetchLinuxX64Runtime")
                .outputs.files.files.map { rootProject.zipTree(it) } })
            from(rootProject.layout.projectDirectory.dir("text/src/resources"))
        }
        tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
            dependsOn(prepareAssets)
            environment("NATIVEKIT_LINUX_TEST_ASSETS", assets.get().asFile.absolutePath)
            inputs.dir(assets).withPropertyName("linuxHostAssets")
        }
    }
    if (providers.gradleProperty("browserHostTests").orNull == "true" && targets.findByName("wasmJs") != null) {
        sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/browserHostTest/kotlin")
        val assets = layout.buildDirectory.dir("browser-test-assets")
        val prepareAssets = tasks.register<Sync>("prepareBrowserHostTestResources") {
            dependsOn(":runtime:fetchTextWasmRuntime", ":runtime:fetchRendererWasmRuntime")
            into(assets)
            from(providers.provider {
                listOf("fetchTextWasmRuntime", "fetchRendererWasmRuntime").flatMap { name ->
                    rootProject.project(":runtime").tasks.getByName(name).outputs.files.files.map { rootProject.zipTree(it) }
                }
            })
            from(rootProject.layout.projectDirectory.dir("text/src/resources"))
        }
        wasmJs { browser { testTask {
            dependsOn(prepareAssets)
            inputs.dir(assets).withPropertyName("browserHostRuntimeResources")
            inputs.dir(project.file("karma.config.d")).withPropertyName("browserHostConfiguration")
            inputs.property("browserExecutable", providers.environmentVariable("CHROME_BIN").orElse("system"))
            environment("NATIVEKIT_HOST_TEST_ASSETS", assets.get().asFile.absolutePath)
            useKarma { useChromeHeadless() }
        } } }
    }
}
