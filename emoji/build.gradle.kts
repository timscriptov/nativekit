plugins { alias(libs.plugins.kotlin.multiplatform) }

val resourcesJar by tasks.registering(Jar::class) {
    archiveClassifier.set("resources")
    from("src/resources")
}
publishing.publications.withType<MavenPublication>().matching { it.name == "kotlinMultiplatform" }.configureEach {
    artifact(resourcesJar)
}
