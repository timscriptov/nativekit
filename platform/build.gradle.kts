@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import org.jetbrains.kotlin.gradle.tasks.CInteropProcess
import org.gradle.api.publish.tasks.GenerateModuleMetadata
import groovy.json.JsonSlurper
import groovy.json.JsonOutput

plugins { alias(libs.plugins.kotlin.multiplatform) }
val usePrebuiltSdlInterop = providers.gradleProperty("usePrebuiltSdlInterop").orNull == "true"
val sdkKotlinCompilerVersion = libs.versions.kotlin.get()
val sdlPins = Properties().apply { rootProject.file("runtime/native-artifacts.properties").inputStream().use(::load) }
val unavailableDesktopPublications = mutableSetOf<String>()
val verifyDesktopPublications = tasks.register("verifyDesktopPublications") {
    group = "verification"
    description = "Checks that desktop host publications carry their transitive SDL ABI without classifier collisions"
    doFirst {
        check(unavailableDesktopPublications.isEmpty()) {
            "Desktop publication verification requires a supported host for: ${unavailableDesktopPublications.sorted().joinToString()}; these targets were not verified"
        }
    }
}
tasks.register("verifyLinuxPublications") { dependsOn(verifyDesktopPublications) }
kotlin {
    targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>().matching {
        it.name in setOf("linuxX64", "linuxArm64", "mingwX64", "macosArm64", "macosX64")
    }.configureEach {
        val targetName = name
        val definitionName = if (targetName == "mingwX64") "sdl2-windows" else "sdl2"
        fun pin(key: String) = requireNotNull(sdlPins.getProperty("sdlInterop.$targetName.$key", sdlPins.getProperty("sdlInterop.$key"))) {
            "Missing SDL CInterop pin for $targetName: $key"
        }
        val binding = compilations.getByName("main").cinterops.create("sdl2") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/$definitionName.def"))
            includeDirs(project.file("src/nativeInterop/include"))
        }
        if (usePrebuiltSdlInterop && !targetName.startsWith("macos")) {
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
                for (key in listOf("source", "compiler", "abi", "header.sha256", "definition.sha256", "sha256"))
                    inputs.property("sdlInterop.$key", pin(key))
                if (targetName == "mingwX64") inputs.property("sdlInterop.windowsHeader.sha256", pin("windowsHeader.sha256"))
                actions.clear()
                doLast {
                    fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    val header = project.file("src/nativeInterop/include/nativekit_sdl2.h").readBytes()
                    val definition = project.file("src/nativeInterop/cinterop/$definitionName.def").readBytes()
                    val windowsHeader = if (targetName == "mingwX64") project.file("src/nativeInterop/include/nativekit_sdl2_windows.h").readBytes() else null
                    check(sha(header) == pin("header.sha256") && sha(definition) == pin("definition.sha256") &&
                        (windowsHeader == null || sha(windowsHeader) == pin("windowsHeader.sha256"))) { "SDL ABI source changed; regenerate and pin its CInterop artifacts" }
                    check(sdkKotlinCompilerVersion == pin("compiler")) { "SDL CInterop compiler pin must match the SDK compiler" }
                    val file = archive.get()
                    check(file.length() <= 16 * 1024 * 1024 && sha(file.readBytes()) == pin("sha256")) { "SDL CInterop archive checksum mismatch" }
                    val bytes = ZipFile(file).use { zip ->
                        val properties = Properties().apply { zip.getInputStream(checkNotNull(zip.getEntry("interop.properties"))).use(::load) }
                        check(properties.getProperty("source") == pin("source"))
                        check(properties.getProperty("compiler") == sdkKotlinCompilerVersion && properties.getProperty("abi") == pin("abi"))
                        check(properties.getProperty("target") == targetName && properties.getProperty("package") == "com.mcal.platform.sdl")
                        val nativeTarget = when (targetName) {
                            "mingwX64" -> "mingw_x64"
                            "linuxArm64" -> "linux_arm64"
                            else -> "linux_x64"
                        }
                        check(properties.getProperty("native_target") == nativeTarget)
                        val actualHeader = zip.getInputStream(checkNotNull(zip.getEntry("include/nativekit_sdl2.h"))).use { it.readNBytes(1024 * 1024) }
                        check(actualHeader.contentEquals(header)) { "SDL CInterop header differs from the SDK source" }
                        if (windowsHeader != null) {
                            val actualWindowsHeader = zip.getInputStream(checkNotNull(zip.getEntry("include/nativekit_sdl2_windows.h"))).use { it.readNBytes(1024 * 1024) }
                            val actualDefinition = zip.getInputStream(checkNotNull(zip.getEntry("interop/$definitionName.def"))).use { it.readNBytes(64 * 1024) }
                            check(actualWindowsHeader.contentEquals(windowsHeader) && actualDefinition.contentEquals(definition)) { "Windows SDL CInterop source differs from the SDK" }
                            check(properties.getProperty("windows.header.sha256") == pin("windowsHeader.sha256") &&
                                properties.getProperty("definition.sha256") == pin("definition.sha256"))
                        }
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
                        check(manifest.getProperty("compiler_version") == sdkKotlinCompilerVersion && manifest.getProperty("abi_version") == pin("abi"))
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
        // JitPack rewrites files of a native variant to the same module filename,
        // losing CInterop classifiers. Give the ABI its own Maven identity, so a
        // normal transitive dependency carries it without consumer metadata rules.
        val capital = targetName.replaceFirstChar(Char::uppercaseChar)
        val abiModule = "platform-sdl2-${targetName.lowercase()}"
        val abiDependencies = configurations.create("${targetName}SdlInteropApi") {
            isCanBeConsumed = false
            isCanBeResolved = false
            dependencies.add(project.dependencies.create("${project.group}:$abiModule:${project.version}@klib"))
        }
        val interop = tasks.named<CInteropProcess>(binding.interopProcessingTaskName)
        val packaged = tasks.register<Zip>("package${capital}SdlInterop") {
            dependsOn(interop)
            from(providers.provider { interop.get().outputFileProvider.get() })
            archiveFileName.set("$abiModule-${project.version}.klib")
            destinationDirectory.set(layout.buildDirectory.dir("libs/sdl-interop"))
            isPreserveFileTimestamps = false
            isReproducibleFileOrder = true
        }
        project.extensions.configure<PublishingExtension> {
            publications.create<MavenPublication>("sdlInterop$capital") {
                artifactId = abiModule
                artifact(packaged) { extension = "klib" }
                pom.packaging = "klib"
            }
        }
        project.afterEvaluate {
            configurations.named("${targetName}ApiElements") {
                extendsFrom(abiDependencies)
            }
            val metadataName = "generateMetadataFileFor${capital}Publication"
            // KGP omits publications for native targets disabled on this host. Their absence
            // must not prevent compiling other targets; the publication verifier stays strict.
            if (metadataName !in tasks.names) {
                unavailableDesktopPublications += targetName
                return@afterEvaluate
            }
            val metadata = tasks.named<GenerateModuleMetadata>(metadataName)
            metadata.configure {
                inputs.property("nativeKitTransitiveSdlAbi", abiModule)
                doLast {
                    // Keep KGP's source component/artifacts intact. Its Maven classifier
                    // remains available, but GMM selects the separately named ABI module.
                    val file = outputFile.get().asFile
                    @Suppress("UNCHECKED_CAST")
                    val model = JsonSlurper().parse(file) as MutableMap<String, Any?>
                    @Suppress("UNCHECKED_CAST")
                    val variants = model["variants"] as List<MutableMap<String, Any?>>
                    val api = variants.single { it["name"] == "${targetName}ApiElements-published" }
                    @Suppress("UNCHECKED_CAST")
                    val files = api["files"] as List<Map<String, Any?>>
                    val selected = files.filterNot { (it["url"] as String).endsWith("-cinterop-sdl2.klib") }
                    check(files.size == 2 && selected.size == 1) { "Unexpected desktop CInterop publication model" }
                    api["files"] = selected
                    file.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(model)) + "\n")
                }
            }
            verifyDesktopPublications.configure {
                dependsOn(metadata, packaged, "generatePomFileForSdlInterop${capital}Publication")
                inputs.file(metadata.flatMap { it.outputFile })
                inputs.file(packaged.flatMap { it.archiveFile })
                doLast {
                    val model = JsonSlurper().parse(metadata.get().outputFile.get().asFile) as Map<*, *>
                    val variants = model["variants"] as List<*>
                    val api = variants.map { it as Map<*, *> }.single { it["name"] == "${targetName}ApiElements-published" }
                    val files = api["files"] as List<*>
                    check(files.size == 1) { "Desktop host variant must publish one KLIB, with a separate transitive ABI" }
                    val dependency = (api["dependencies"] as List<*>).map { it as Map<*, *> }.single { it["module"] == abiModule }
                    val selector = (dependency["thirdPartyCompatibility"] as Map<*, *>)["artifactSelector"] as Map<*, *>
                    check(selector["extension"] == "klib") { "SDL ABI dependency must select its KLIB" }
                    ZipFile(packaged.get().archiveFile.get().asFile).use { zip ->
                        val manifest = Properties().apply { zip.getInputStream(checkNotNull(zip.getEntry("default/manifest"))).use(::load) }
                        check(manifest.getProperty("package") == "com.mcal.platform.sdl" && manifest.getProperty("interop") == "true")
                        check(manifest.getProperty("native_targets") == when (targetName) {
                            "mingwX64" -> "mingw_x64"
                            "linuxArm64" -> "linux_arm64"
                            "linuxX64" -> "linux_x64"
                            "macosArm64" -> "macos_arm64"
                            "macosX64" -> "macos_x64"
                            else -> error("Unknown desktop target: $targetName")
                        })
                    }
                    logger.lifecycle("Verified desktop publication and transitive SDL ABI for $targetName")
                }
            }
        }
    }
    sourceSets.getByName("commonMain").dependencies {
        api(project(":ui-renderer"))
        api(project(":lifecycle"))
        api(project(":io"))
        api(project(":capture"))
        api(project(":audio"))
        api(project(":media"))
        api(project(":webview"))
        api(project(":savedstate"))
        api(project(":image-ui"))
        api(project(":storage"))
        api(libs.coroutines)
    }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test); implementation(libs.atomicfu) }
    val desktopTargets = targets.withType<org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget>()
        .filter { it.name in setOf("linuxX64", "linuxArm64", "mingwX64", "macosArm64", "macosX64") }
    if (desktopTargets.isNotEmpty()) {
        val common = sourceSets.getByName("commonMain")
        val native = sourceSets.maybeCreate("nativeMain").apply { if (common !in dependsOn) dependsOn(common) }
        val desktop = sourceSets.maybeCreate("desktopMain").apply { dependsOn(native) }
        if (desktopTargets.any { it.name.startsWith("linux") }) {
            val linux = sourceSets.maybeCreate("linuxMain").apply { dependsOn(desktop) }
            // Both hosts share one public KLIB. GTK/WebKit code is resolved from the
            // optional helper only when selected; this CInterop carries structs only.
            val host = sourceSets.maybeCreate("linuxGtkMain").apply {
                dependsOn(linux)
            }
            desktopTargets.filter { it.name.startsWith("linux") }.forEach {
                val leaf = it.compilations.getByName("main").defaultSourceSet
                if (host !in leaf.dependsOn) leaf.dependsOn(host)
                it.compilations.getByName("main").cinterops.create("gtkHost") {
                    definitionFile.set(project.file("src/nativeInterop/cinterop/gtk-host.def"))
                    includeDirs(rootProject.file("webview/native/linux"))
                }
            }
        }
        desktopTargets.filter { it.name == "mingwX64" }.forEach { it.compilations.getByName("main").defaultSourceSet.dependsOn(desktop) }
        desktopTargets.filter { it.name.startsWith("macos") }.forEach {
            sourceSets.getByName("macosMain").dependsOn(desktop)
        }
    }
    if (providers.gradleProperty("linuxHostTests").orNull == "true" && targets.findByName("linuxX64") != null) {
        sourceSets.getByName("linuxX64Test").kotlin.srcDir("src/linuxHostTest/kotlin")
        val assets = layout.buildDirectory.dir("linux-test-assets")
        val runtimePath=providers.gradleProperty("linuxHostTestRuntime").orNull
        val runtimeSha=providers.gradleProperty("linuxHostTestRuntimeSha256").orNull
        require((runtimePath==null)==(runtimeSha==null)) { "Set both linuxHostTestRuntime and linuxHostTestRuntimeSha256 for a fresh Linux host runtime" }
        val freshRuntime=runtimePath?.let { path ->
            val file=File(path)
            require(file.isAbsolute && path.isNotBlank()) { "linuxHostTestRuntime must be an absolute path" }
            require(runtimeSha!!.matches(Regex("[0-9a-f]{64}"))) { "linuxHostTestRuntimeSha256 must be a lowercase SHA-256" }
            file.canonicalFile
        }
        fun hostRuntimeSha(file: java.io.File): String {
            val digest=MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { input -> val bytes=ByteArray(65536);while(true){val n=input.read(bytes);if(n<0)break;digest.update(bytes,0,n)} }
            return digest.digest().joinToString(""){"%02x".format(it)}
        }
        val prepareAssets = tasks.register<Sync>("prepareLinuxHostTestResources") {
            into(assets)
            if(freshRuntime!=null) {
                inputs.file(freshRuntime).withPropertyName("freshHostRuntime").withPathSensitivity(PathSensitivity.NONE)
                inputs.property("freshHostRuntimeSha256",runtimeSha!!)
                from(freshRuntime) { into("lib");rename { "libnativekit_runtime.so" } }
                doFirst {
                    check(freshRuntime.isFile && freshRuntime.length()>0) { "Fresh Linux host runtime is missing" }
                    check(hostRuntimeSha(freshRuntime)==runtimeSha) { "Fresh Linux host runtime SHA-256 mismatch" }
                }
                doLast {
                    val staged=assets.get().asFile.resolve("lib/libnativekit_runtime.so")
                    check(staged.isFile && hostRuntimeSha(staged)==runtimeSha) { "Staged Linux host runtime SHA-256 mismatch" }
                }
            } else {
                dependsOn(":runtime:fetchLinuxX64Runtime")
                from(providers.provider { rootProject.project(":runtime").tasks.getByName("fetchLinuxX64Runtime")
                    .outputs.files.files.map { rootProject.zipTree(it) } })
            }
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
        evaluationDependsOn(":rhi")
        val rendererResources=rootProject.project(":rhi").tasks.named("wasmResourcesJar")
        evaluationDependsOn(":text")
        evaluationDependsOn(":image")
        val textResources=rootProject.project(":text").tasks.named("wasmResourcesJar")
        val imageResources=rootProject.project(":image").tasks.named("imageResourcesJar")
        val assets = layout.buildDirectory.dir("browser-test-assets")
        val prepareAssets = tasks.register<Sync>("prepareBrowserHostTestResources") {
            dependsOn(textResources, imageResources, rendererResources)
            into(assets)
            from(textResources.map { rootProject.zipTree(it.outputs.files.singleFile) }) { exclude("META-INF/**") }
            from(imageResources.map { rootProject.zipTree(it.outputs.files.singleFile) }) { exclude("META-INF/**") }
            from(rendererResources.map { rootProject.zipTree(it.outputs.files.singleFile) }) { exclude("META-INF/**") }
            from(rootProject.layout.projectDirectory.dir("text/src/resources"))
            if (providers.gradleProperty("mediaHostTests").orNull == "true") {
                evaluationDependsOn(":media")
                val media=rootProject.project(":media").tasks.named("mediaResourcesJar")
                dependsOn(media)
                from(media.map { rootProject.zipTree(it.outputs.files.singleFile) }) { exclude("META-INF/**") }
            }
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
    if (providers.gradleProperty("mediaHostTests").orNull == "true") {
        if (targets.findByName("linuxX64") != null && providers.gradleProperty("linuxHostTests").orNull == "true")
            sourceSets.getByName("linuxX64Test").kotlin.srcDir("src/linuxMediaHostTest/kotlin")
        if (targets.findByName("wasmJs") != null && providers.gradleProperty("browserHostTests").orNull == "true")
            sourceSets.getByName("wasmJsTest").kotlin.srcDir("src/browserMediaHostTest/kotlin")
    }
}
