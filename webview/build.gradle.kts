import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.getByName("commonMain").dependencies {
        api(libs.coroutines)
        api(project(":ui"))
    }
    sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
    val embeddedTargets = targets.withType<KotlinNativeTarget>().filter {
        it.name.startsWith("androidNative") || it.name.startsWith("linux") || it.name == "mingwX64"
    }
    if (embeddedTargets.isNotEmpty()) {
        val embedded = sourceSets.create("nativeEmbeddedMain") { dependsOn(sourceSets.getByName("commonMain")) }
        embeddedTargets.forEach { target ->
            target.compilations.getByName("main").defaultSourceSet.dependsOn(embedded)
            target.compilations.getByName("main").cinterops.create("webview") {
                definitionFile.set(project.file("src/nativeInterop/cinterop/webview.def"))
                includeDirs(project.file("src/nativeInterop/include"))
            }
        }
    }
}
