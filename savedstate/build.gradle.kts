plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.commonMain.dependencies {
    api(libs.serialization.json)
    api(libs.coroutines)
}
