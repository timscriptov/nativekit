import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.getByName("commonMain").dependencies {
        api(project(":ui-renderer"))
        api(project(":lifecycle"))
        api(libs.coroutines)
    }
    targets.withType<KotlinNativeTarget>().matching { it.name.startsWith("androidNative") }.configureEach {
        compilations.getByName("main").cinterops.create("androidHost") {
            definitionFile.set(project.file("src/nativeInterop/cinterop/androidHost.def"))
            includeDirs(project.file("src/nativeInterop/include"))
        }
    }
}
