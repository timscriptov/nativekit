plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies {
    api(project(":input"))
    implementation(project(":localization"))
    api(project(":emoji"))
}
