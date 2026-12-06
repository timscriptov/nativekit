plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies {
    api(libs.coroutines)
    api(libs.serialization.json)
    api(project(":lifecycle"))
    api(project(":savedstate"))
    api(project(":viewmodel"))
}
kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
