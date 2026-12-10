plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies {
    api(project(":input"))
    api(project(":runtime-core"))
    api(project(":lifecycle"))
    api(project(":savedstate"))
    implementation(project(":localization"))
    api(project(":emoji"))
}

kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
