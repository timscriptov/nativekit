import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies {
    api(project(":ui")); api(project(":rhi")); api(project(":lifecycle")); api(project(":savedstate")); api(libs.coroutines)
}
kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }

// Physical source sharing keeps each OS's sysconf constants in its own commonized group.
kotlin.sourceSets.matching { it.name == "linuxMain" || it.name == "androidNativeMain" }.configureEach {
    kotlin.srcDir("src/procMain/kotlin")
}
kotlin.targets.withType<KotlinNativeTarget>().configureEach {
    if (name == "mingwX64") compilations.getByName("main").cinterops.create("processMemory") {
        defFile(project.file("src/nativeInterop/cinterop/process_memory_windows.def"))
        includeDirs(project.file("src/nativeInterop/cinterop"))
    }
}
