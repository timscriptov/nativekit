plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies {
    api(project(":io")); api(project(":net")); api(libs.coroutines)
    implementation(libs.kotlincrypto.sha2)
}
kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
