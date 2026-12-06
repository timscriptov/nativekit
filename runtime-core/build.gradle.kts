plugins { alias(libs.plugins.kotlin.multiplatform) }
kotlin.sourceSets.commonMain.dependencies { implementation(libs.coroutines) }
kotlin.sourceSets.commonTest.dependencies { implementation(libs.coroutines.test) }
