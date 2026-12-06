plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies {
    api(libs.coroutines)
    api(libs.serialization.json)
}
