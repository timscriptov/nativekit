import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies {
    api(project(":input"))
    api(project(":text"))
    api(project(":runtime-core"))
    api(project(":lifecycle"))
    api(project(":savedstate"))
    implementation(project(":localization"))
    implementation(libs.atomicfu)
    api(project(":emoji"))
}

kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }

kotlin.sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }

if (providers.gradleProperty("textTests").orNull == "true") kotlin.sourceSets.matching { it.name == "linuxX64Test" }.configureEach { kotlin.srcDir("src/fontTest/kotlin") }

if (kotlin.targets.withType<KotlinNativeTarget>().isNotEmpty()) {
    val native=kotlin.sourceSets.getByName("nativeMain")
    val posix=kotlin.sourceSets.create("posixMain") { dependsOn(native) }
    kotlin.targets.withType<KotlinNativeTarget>().configureEach {
        if(name!="mingwX64")compilations.getByName("main").defaultSourceSet.dependsOn(posix)
    }
}
