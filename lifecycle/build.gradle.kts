plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.getByName("commonMain").dependencies { api(libs.coroutines); implementation(libs.atomicfu) }
kotlin.sourceSets.getByName("commonTest").dependencies { implementation(libs.coroutines.test) }
