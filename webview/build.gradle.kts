import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.getByName("commonMain").dependencies {
        api(libs.coroutines)
        api(project(":ui"))
        implementation(libs.atomicfu)
    }
    sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
    val embeddedTargets = targets.withType<KotlinNativeTarget>().filter {
        it.name.startsWith("androidNative") || it.name.startsWith("linux") || it.name == "mingwX64"
    }
    if (embeddedTargets.isNotEmpty()) {
        val embedded = sourceSets.maybeCreate("nativeEmbeddedMain").apply { dependsOn(sourceSets.getByName("commonMain")) }
        val posix = sourceSets.maybeCreate("posixEmbeddedMain").apply { dependsOn(embedded) }
        val embeddedTests = sourceSets.maybeCreate("nativeEmbeddedTest").apply { dependsOn(sourceSets.getByName("commonTest")) }
        embeddedTargets.forEach { target ->
            target.compilations.getByName("main").defaultSourceSet.dependsOn(if (target.name == "mingwX64") embedded else posix)
            target.compilations.findByName("test")?.defaultSourceSet?.dependsOn(embeddedTests)
            target.compilations.getByName("main").cinterops.create("webview") {
                definitionFile.set(project.file("src/nativeInterop/cinterop/webview.def"))
                includeDirs(project.file("src/nativeInterop/include"))
            }
        }
    }
}

// Native helper builds and artifact publications remain explicitly requested tasks.
apply(from = "native/artifacts.gradle.kts")
