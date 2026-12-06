plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.commonMain.dependencies {
    api(libs.coroutines)
    api(libs.serialization.json)
}
