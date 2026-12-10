@file:OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)

import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import java.io.File
import java.security.MessageDigest
plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.commonMain.dependencies { api(project(":io")); implementation(libs.atomicfu) }
    sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
    if(providers.gradleProperty("storageRuntimeTests").orNull=="true") {
        sourceSets.commonTest.get().kotlin.srcDir("src/runtimeConformanceTest/kotlin")
        targets.findByName("wasmJs")?.let { wasmJs { browser { testTask { useKarma { useChromeHeadless() } } } } }
    }
    if(providers.gradleProperty("storageSecretRuntimeTests").orNull=="true") {
        sourceSets.matching { it.name == "linuxX64Test" }.configureEach {
            kotlin.srcDir("src/nativeSecretRuntimeTest/kotlin")
        }
        tasks.matching { it.name == "linuxX64Test" }.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeTest>().configureEach {
            val runtimePath=providers.gradleProperty("storageSecretRuntimePath")
            val expectedHash=providers.gradleProperty("storageSecretRuntimeSha256")
            val expectedBackend=providers.gradleProperty("storageSecretExpectedBackend")
            outputs.upToDateWhen { false }
            doFirst {
                check(expectedBackend.orNull=="LinuxSecretService") { "Set -PstorageSecretExpectedBackend=LinuxSecretService for the isolated Linux vault" }
                val supplied=runtimePath.orNull ?: error("Set -PstorageSecretRuntimePath to the fresh runtime library")
                val file=File(supplied)
                check(file.isAbsolute && file.isFile && file.name=="libnativekit_runtime.so") { "Expected an absolute path to the fresh libnativekit_runtime.so" }
                val hash=expectedHash.orNull ?: error("Set -PstorageSecretRuntimeSha256 to the fresh runtime SHA-256")
                check(hash.matches(Regex("[0-9a-f]{64}"))) { "Runtime SHA-256 must be lowercase hexadecimal" }
                val digest=MessageDigest.getInstance("SHA-256")
                file.inputStream().buffered().use { input -> val bytes=ByteArray(65536); while(true) { val n=input.read(bytes);if(n<0)break;digest.update(bytes,0,n) } }
                check(digest.digest().joinToString(""){"%02x".format(it)}==hash) { "Fresh runtime SHA-256 mismatch" }
                check(System.getenv("LD_PRELOAD").isNullOrEmpty()) { "LD_PRELOAD must be empty for the secret runtime gate" }
                environment("LD_LIBRARY_PATH",file.canonicalFile.parent)
                environment("NATIVEKIT_SECRET_TEST_RUNTIME",file.canonicalPath)
            }
        }
    }
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val posix=sourceSets.create("posixMain") { dependsOn(sourceSets.getByName("nativeMain")) }
        sourceSets.matching { it.name in setOf("linuxMain", "appleMain", "androidNativeMain") }.configureEach { dependsOn(posix) }
        targets.withType<KotlinNativeTarget>().configureEach { if(name!="mingwX64")compilations.getByName("main").defaultSourceSet.dependsOn(posix) }
    }
}
