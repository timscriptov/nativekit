plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies { api(project(":runtime-core")); implementation(libs.coroutines) }
kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
