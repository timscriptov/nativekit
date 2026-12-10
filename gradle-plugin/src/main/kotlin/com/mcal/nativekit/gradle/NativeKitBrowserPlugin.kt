@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

package com.mcal.nativekit.gradle

import org.gradle.api.DefaultTask
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.ListProperty
import org.gradle.api.tasks.*
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import java.io.File
import java.util.Properties
import java.util.zip.ZipFile

@CacheableTask
public abstract class GenerateBrowserLauncher : DefaultTask() {
    @get:Input public abstract val applicationFactory: Property<String>
    @get:Input public abstract val applicationId: Property<String>
    @get:Input public abstract val label: Property<String>
    @get:OutputDirectory public abstract val directory: DirectoryProperty

    init { applicationId.convention("com.example.nativekit") }
    @TaskAction public fun generate() {
        val factory = applicationFactory.get()
        val id = validatedLauncherId(applicationId.get())
        require(factory.matches(Regex("[A-Za-z_][A-Za-z_0-9]*(\\.[A-Za-z_][A-Za-z_0-9]*)+"))) {
            "nativekit.applicationFactory must be the qualified name of a commonMain application class"
        }
        val title = label.get().replace("&", "&amp;").replace("<", "&lt;")
            .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
        val root = directory.get().asFile
        File(root, "kotlin/NativeKitBrowserEntry.kt").apply {
            parentFile.mkdirs()
            writeText("""
                package com.mcal.nativekit.launcher
                import com.mcal.platform.withIdentity
                fun main() {
                    com.mcal.platform.browser.NativeKitBrowser.launchPage { $factory().withIdentity(com.mcal.platform.ApplicationIdentity("$id", "public")) }
                }
            """.trimIndent() + "\n")
        }
        File(root, "resources/index.html").apply {
            parentFile.mkdirs()
            writeText("""
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover">
                  <meta name="theme-color" content="#101820">
                  <title>$title</title>
                  <style>
                    html,body{margin:0;width:100%;height:100%;background:#101820;color:#f5f7fa;font:16px system-ui,sans-serif}
                    #nativekit-startup{position:fixed;inset:0;z-index:2147483647;display:grid;place-content:center;text-align:center;padding:24px}
                    #nativekit-startup h1{font-size:24px;margin:0 0 16px}
                    #nativekit-startup p{color:#c0cad5;margin:0 0 20px}
                    #nativekit-startup .wave{height:6px;border-radius:4px;background:linear-gradient(100deg,#283746 25%,#91bdf0 50%,#283746 75%);background-size:200% 100%;animation:nativekit-wave 1.5s ease-in-out infinite}
                    #nativekit-startup button{border:0;border-radius:24px;padding:12px 24px;font:inherit;background:#3388ee;color:white;cursor:pointer}
                    @keyframes nativekit-wave{from{background-position:200% 0}to{background-position:-200% 0}}
                    @media(prefers-reduced-motion:reduce){#nativekit-startup .wave{animation:none}}
                  </style>
                </head>
                <body>
                  <div id="nativekit-startup" role="status" aria-live="polite">
                    <h1>$title</h1><p>Loading application…</p><div class="wave" aria-hidden="true"></div>
                    <noscript>JavaScript is required to open this application.</noscript>
                  </div>
                  <script src="nativekit-loader.js" defer onerror="document.querySelector('#nativekit-startup p').textContent='Could not load the application. Please reload this page.';document.querySelector('#nativekit-startup .wave').hidden=true"></script>
                </body>
                </html>
            """.trimIndent() + "\n")
        }
        // This runs before Kotlin/Wasm exists, so unsupported Wasm or a missing app chunk
        // can still replace the loading state with an actionable error.
        File(root, "resources/nativekit-loader.js").writeText("""
            (() => {
              const panel = document.getElementById('nativekit-startup');
              let failed = false;
              const cleanup = () => {
                window.removeEventListener('error', fail);
                window.removeEventListener('unhandledrejection', fail);
                window.removeEventListener('pagehide', cleanup);
                observer.disconnect();
              };
              const fail = () => {
                if (failed || !panel.isConnected) return;
                failed = true;
                cleanup();
                panel.setAttribute('role', 'alert');
                const message = document.createElement('p');
                message.textContent = 'Could not open the application. Please try again.';
                const retry = document.createElement('button');
                retry.type = 'button'; retry.textContent = 'Try again';
                retry.onclick = () => location.reload();
                panel.replaceChildren(message, retry);
                retry.focus({preventScroll: true});
              };
              const observer = new MutationObserver(() => { if (!panel.isConnected) cleanup(); });
              observer.observe(document.body, {childList: true});
              window.addEventListener('error', fail);
              window.addEventListener('unhandledrejection', fail);
              window.addEventListener('pagehide', cleanup);
              const application = document.createElement('script');
              application.src = 'nativekit-app.js'; application.onerror = fail;
              document.head.appendChild(application);
            })();
        """.trimIndent() + "\n")
    }
}

/** Extracts SDK resources without allowing a dependency to replace application code or HTML. */
@CacheableTask
public abstract class PrepareBrowserResources : DefaultTask() {
    @get:InputFiles @get:PathSensitive(PathSensitivity.NONE)
    public abstract val archives: ConfigurableFileCollection
    @get:Input public abstract val requiredPaths: ListProperty<String>
    @get:OutputDirectory public abstract val directory: DirectoryProperty

    init { requiredPaths.convention(emptyList()) }

    @TaskAction public fun unpack() {
        // Validate into a staging directory so a bad archive preserves the last usable output.
        val output = directory.get().asFile
        val staging = File(temporaryDir, "resources").apply { deleteRecursively(); mkdirs() }
        var total = 0L
        try {
            archives.files.sortedBy { it.name }.forEach { archive ->
                ZipFile(archive).use { zip ->
                    zip.entries().asSequence().filterNot { it.isDirectory || it.name.startsWith("META-INF/") }.forEach { entry ->
                        val name = entry.name
                        check(!name.contains('\\') && name.split('/').none { it == "." || it == ".." || it.isEmpty() } &&
                            (name.startsWith("fonts/") || name.startsWith("nativekit/"))) { "Invalid NativeKit browser resource path: $name" }
                        val destination = File(staging, name)
                        check(destination.toPath().normalize().startsWith(staging.toPath())) { "Invalid browser resource path" }
                        val bytes = zip.getInputStream(entry).use { input ->
                            val bytes = input.readNBytes(32 * 1024 * 1024 + 1)
                            check(bytes.size <= 32 * 1024 * 1024) { "Browser resource exceeds its byte limit: $name" }
                            bytes
                        }
                        total += bytes.size
                        check(total <= 128L * 1024 * 1024) { "Browser resource archives exceed their total byte limit" }
                        if (destination.exists()) {
                            check(destination.readBytes().contentEquals(bytes)) { "Conflicting NativeKit browser resources: $name" }
                        } else {
                            destination.parentFile.mkdirs(); destination.writeBytes(bytes)
                        }
                    }
                }
            }
            requiredPaths.get().forEach { path ->
                check(File(staging, path).isFile) { "Missing NativeKit browser resource: $path" }
            }
            output.deleteRecursively(); output.parentFile.mkdirs()
            check(staging.renameTo(output) || staging.copyRecursively(output)) { "Cannot install browser resources" }
        } finally { staging.deleteRecursively() }
    }
}

/** Supplies the browser host and resources; no Android SDK or application platform sources are needed. */
public class NativeKitBrowserPlugin : Plugin<Project> {
    override fun apply(project: Project): Unit = with(project) {
        pluginManager.apply(NativeKitBasePlugin::class.java)
        val version = nativeKitVersion()
        val extension = extensions.getByType(NativeKitApplicationExtension::class.java)
        val kotlin = extensions.getByType(KotlinMultiplatformExtension::class.java)
        val target = kotlin.wasmJs()
        target.browser { browser -> browser.commonWebpackConfig { it.outputFileName = "nativekit-app.js" } }
        target.binaries.executable()
        val main = target.compilations.getByName("main")
        val launcher = tasks.register("generateNativeKitBrowserLauncher", GenerateBrowserLauncher::class.java) {
            it.applicationFactory.set(extension.applicationFactory)
            it.applicationId.set(extension.applicationId)
            it.label.set(extension.label)
            it.directory.set(layout.buildDirectory.dir("generated/nativekit/browser-launcher"))
        }
        main.defaultSourceSet.kotlin.srcDir(launcher.flatMap { it.directory.dir("kotlin") })
        main.defaultSourceSet.resources.srcDir(launcher.flatMap { it.directory.dir("resources") })

        val resources = configurations.create("nativeKitBrowserResources") {
            it.isCanBeConsumed = false; it.isTransitive = false
        }
        val sdkModules = provider {
            val selected = configurations.getByName(main.compileDependencyConfigurationName)
                .incoming.resolutionResult.allComponents.mapNotNull { it.id as? ModuleComponentIdentifier }
                .filter { it.group == "com.github.timscriptov.nativekit" }
            check(selected.all { it.version == version }) {
                "NativeKit browser plugin and SDK libraries must use the same release ($version)"
            }
            selected.map { it.module.removeSuffix("-wasm-js") }.toSet()
        }
        resources.dependencies.addAllLater(sdkModules.map { modules ->
            buildList {
                add(dependencies.create("com.github.timscriptov.nativekit:rhi:$version:wasm-resources@jar"))
                add(dependencies.create("com.github.timscriptov.nativekit:text:$version:wasm-resources@jar"))
                add(dependencies.create("com.github.timscriptov.nativekit:text:$version:resources@jar"))
                for (optional in listOf("qr", "zip", "media", "webrtc", "image")) if (optional in modules) {
                    add(dependencies.create("com.github.timscriptov.nativekit:$optional:$version:resources@jar"))
                }
            }
        })
        val prepare = tasks.register("prepareNativeKitBrowserResources", PrepareBrowserResources::class.java) {
            it.archives.from(resources)
            val rendererVersion = Properties().apply {
                NativeKitBrowserPlugin::class.java.getResourceAsStream("/nativekit-runtime.properties")!!.use(::load)
            }.getProperty("rendererWasm.release").removePrefix("renderer-wasm-")
            it.requiredPaths.set(sdkModules.map { modules -> listOf(
                "nativekit/renderer/$rendererVersion/nativekit-renderer.mjs",
                "nativekit/renderer/$rendererVersion/nativekit-canvas2d.mjs",
                "nativekit/renderer/$rendererVersion/renderer_bg.wasm",
                "nativekit/text/nativekit-text.wasm", "nativekit/text/nativekit-text-engine.mjs",
                "fonts/Inter.ttf", "fonts/JetBrainsMono-Regular.ttf", "fonts/NotoSerif.ttf",
                "fonts/NotoSansArabic.ttf", "fonts/NotoSansHebrew.ttf",
            ) + (if ("media" in modules) listOf(
                "nativekit/media/nativekit-media.mjs", "nativekit/media/nativekit-media-worker.mjs",
                "nativekit/media/nativekit-media-engine.mjs", "nativekit/media/nativekit-video-color.mjs", "nativekit/media/nativekit-media.wasm",
                "nativekit/media/LICENSE.txt", "nativekit/media/SOURCE.txt", "nativekit/media/Cargo.lock",
                "nativekit/media/licenses/dependencies.json",
            ) else emptyList()) + (if ("webrtc" in modules) listOf(
                "nativekit/webrtc/nativekit-webrtc.mjs",
            ) else emptyList()) + (if ("image" in modules) listOf(
                "nativekit/image/nativekit-image.mjs", "nativekit/image/nativekit-image-worker.mjs", "nativekit/image/nativekit-image.wasm",
            ) else emptyList()) })
            it.directory.set(layout.buildDirectory.dir("generated/nativekit/browser-resources"))
        }
        main.defaultSourceSet.resources.srcDir(prepare.flatMap { it.directory })
    }
}
