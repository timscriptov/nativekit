plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies {
    implementation(project(":localization"))
    api(project(":emoji"))
}
