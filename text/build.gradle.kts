import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin {
    if (targets.withType<KotlinNativeTarget>().isNotEmpty()) {
        val native=sourceSets.getByName("nativeMain")
        val posix=sourceSets.create("posixMain") { dependsOn(native) }
        targets.withType<KotlinNativeTarget>().configureEach {
            if(name!="mingwX64")compilations.getByName("main").defaultSourceSet.dependsOn(posix)
        }
    }
    if(providers.gradleProperty("textTests").orNull=="true")sourceSets.matching{it.name=="linuxX64Test"}.configureEach{kotlin.srcDir("src/nativeTest/kotlin")}
}
val fonts=tasks.register<Jar>("fontResourcesJar") { archiveClassifier.set("resources");from("src/resources") }
publishing.publications.withType<MavenPublication>().matching{it.name=="kotlinMultiplatform"}.configureEach{artifact(fonts)}
