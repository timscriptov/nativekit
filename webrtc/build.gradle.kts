@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
val browserResources = tasks.register<Jar>("webrtcResourcesJar") {
    archiveClassifier.set("resources")
    isPreserveFileTimestamps=false; isReproducibleFileOrder=true
    from("src/wasmJsMain/resources")
}
publishing.publications.withType<MavenPublication>().matching { it.name == "kotlinMultiplatform" }.configureEach { artifact(browserResources) }
kotlin {
    sourceSets.commonMain.dependencies {
        api(project(":runtime-core")); api(project(":audio")); api(project(":capture"))
        api(libs.coroutines); implementation(libs.atomicfu); implementation(libs.serialization.json)
    }
    sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }
    if(targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val posix=sourceSets.create("posixMain") { dependsOn(sourceSets.getByName("nativeMain")) }
        targets.withType<KotlinNativeTarget>().configureEach { if(name!="mingwX64")compilations.getByName("main").defaultSourceSet.dependsOn(posix) }
    }
}
