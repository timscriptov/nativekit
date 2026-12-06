plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.getByName("commonMain").dependencies {
        api(project(":ui-renderer"))
        api(project(":lifecycle"))
        api(project(":io"))
        api(libs.coroutines)
    }
}
