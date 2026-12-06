plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.matching { it.name == "wasmJsMain" }.configureEach {
    dependencies { api(libs.coroutines); api(libs.serialization.json) }
}
