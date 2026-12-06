plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies { implementation(libs.coroutines) }
kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
