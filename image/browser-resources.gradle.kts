extensions.extraProperties.set("nativekitWasmSpec", mapOf(
    "component" to "image", "crate" to "nativekit-image", "task" to "buildImageBrowserResources",
    "output" to "nativekit-image.wasm", "modules" to listOf("nativekit-image.mjs", "nativekit-image-worker.mjs"),
    "maxMemory" to 1073741824L, "cargoProperty" to "nativekit.imageCargoTargetDir",
    "directory" to "browser-resources", "recipe" to "browser-resources.gradle.kts",
))
apply(from = rootProject.file("gradle/native-wasm-resources.gradle.kts"))
val buildImageResources = tasks.named("buildImageBrowserResources")
tasks.register<Jar>("imageResourcesJar") {
    dependsOn(buildImageResources)
    archiveClassifier.set("resources"); isPreserveFileTimestamps = false; isReproducibleFileOrder = true
    from(layout.buildDirectory.dir("browser-resources"))
}
