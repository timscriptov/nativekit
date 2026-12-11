import org.gradle.api.publish.maven.tasks.PublishToMavenLocal
import org.gradle.api.publish.maven.tasks.PublishToMavenRepository
import org.gradle.api.publish.tasks.GenerateModuleMetadata

plugins { alias(libs.plugins.kotlin.multiplatform) }

val uiContractCase = providers.gradleProperty("uiContractCase").orElse("positive").get()
require(uiContractCase in setOf("positive", "privacy", "context")) {
    "uiContractCase must be positive, privacy, or context"
}

// Keep case outputs separate so changing the selected source tree cannot reuse another case's KLIB.
layout.buildDirectory.set(layout.projectDirectory.dir("build/$uiContractCase"))

kotlin.sourceSets.getByName("commonMain").apply {
    kotlin.srcDir(layout.projectDirectory.dir("$uiContractCase/src/commonMain/kotlin"))
    dependencies {
        implementation(project(":platform")) {
            listOf("linuxx64", "linuxarm64", "mingwx64", "macosarm64", "macosx64").forEach {
                exclude(group = "com.github.timscriptov.nativekit", module = "platform-sdl2-$it")
            }
        }
    }
}

// This external-consumer fixture is never an SDK publication.
tasks.withType<PublishToMavenRepository>().configureEach { enabled = false }
tasks.withType<PublishToMavenLocal>().configureEach { enabled = false }
tasks.withType<GenerateModuleMetadata>().configureEach { enabled = false }
