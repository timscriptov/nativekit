import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies {
    api(project(":assets")); api(project(":runtime-core")); api(libs.coroutines)
}
kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
kotlin {
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val posix = sourceSets.create("posixMain") { dependsOn(sourceSets.getByName("nativeMain")) }
        targets.withType<KotlinNativeTarget>().configureEach {
            if (name != "mingwX64") compilations.getByName("main").defaultSourceSet.dependsOn(posix)
        }
    }
}
