plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies {
    api(project(":ui")); api(project(":rhi")); api(project(":lifecycle")); api(project(":savedstate")); api(libs.coroutines)
}
kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
