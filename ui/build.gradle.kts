plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.commonMain.dependencies {
    implementation(project(":localization"))
    api(project(":emoji"))
}
