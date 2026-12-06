plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.commonMain.dependencies {
    api(libs.coroutines)
    implementation(libs.atomicfu)
}
kotlin.sourceSets.matching {
    it.name in setOf("linuxMain", "androidNativeMain", "iosMain", "macosMain")
}.configureEach { kotlin.srcDir("src/posixMain/kotlin") }
