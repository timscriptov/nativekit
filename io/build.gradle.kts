import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies { api(project(":runtime-core")); implementation(libs.coroutines) }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach {
        dependencies { implementation(libs.kotlinx.browser) }
    }
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val native = sourceSets.getByName("nativeMain")
        val posix = sourceSets.create("posixMain") { dependsOn(native) }
        targets.withType<KotlinNativeTarget>().configureEach {
            if (name != "mingwX64") compilations.getByName("main").defaultSourceSet.dependsOn(posix)
        }
    }
}
