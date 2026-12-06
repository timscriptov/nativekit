import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    val native = sourceSets.maybeCreate("nativeMain").apply { dependsOn(sourceSets.getByName("commonMain")) }
    val posix = sourceSets.create("posixMain") { dependsOn(native) }
    targets.withType<KotlinNativeTarget>().configureEach {
        compilations.getByName("main").defaultSourceSet.dependsOn(if (name == "mingwX64") native else posix)
    }
    if (providers.gradleProperty("wgpuTests").orNull == "true") {
        sourceSets.matching { it.name == "linuxX64Test" }.configureEach {
            kotlin.srcDir("src/gpuTest/kotlin")
            dependencies { implementation(libs.coroutines) }
        }
    }
}
