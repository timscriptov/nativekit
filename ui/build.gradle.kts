plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies {
    api(project(":input"))
    api(project(":text"))
    api(project(":lifecycle"))
    api(project(":savedstate"))
    implementation(project(":localization"))
    api(project(":emoji"))
}

kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }

kotlin.sourceSets.matching { it.name == "wasmJsMain" }.configureEach { dependencies { implementation(libs.kotlinx.browser) } }

if (providers.gradleProperty("textTests").orNull == "true") kotlin.sourceSets.matching { it.name == "linuxX64Test" }.configureEach { kotlin.srcDir("src/fontTest/kotlin") }
