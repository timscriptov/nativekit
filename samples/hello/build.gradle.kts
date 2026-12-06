import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.getByName("commonMain").dependencies { implementation(project(":platform")) }
    targets.withType<KotlinNativeTarget>().matching { it.name.startsWith("androidNative") }.configureEach {
        binaries.sharedLib {
            baseName = "nativekit_app"
            linkerOpts("-Wl,-z,max-page-size=16384")
        }
    }
}
