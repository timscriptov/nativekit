plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    sourceSets.getByName("commonMain").dependencies { api(project(":text")) }
    if (providers.gradleProperty("editorTextTests").orNull == "true") {
        sourceSets.matching { it.name == "linuxX64Test" }.configureEach {
            kotlin.srcDir("src/fontTest/kotlin")
            dependencies { implementation(libs.coroutines) }
        }
    }
}
