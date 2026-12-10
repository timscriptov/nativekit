plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies { api(libs.coroutines); api(project(":runtime-core")) }
kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
