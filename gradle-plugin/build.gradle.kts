import java.io.File

plugins {
    kotlin("jvm")
    `java-gradle-plugin`
}
repositories { google(); mavenCentral() }
dependencies {
    implementation("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    implementation("com.android.tools.build:gradle:8.13.2")
    testImplementation(gradleTestKit())
    testImplementation(kotlin("test"))
}
kotlin { jvmToolchain(17) }
sourceSets.test {
    java.srcDir(rootProject.file("platform/src/androidHost/java"))
    java.include("**/NativeKitEditSession.java")
    java.include("**/NativeKitPermissionQueue.java")
}
gradlePlugin {
    plugins.create("nativeKitUiCompiler") {
        id = "com.mcal.nativekit.ui"
        implementationClass = "com.mcal.nativekit.gradle.NativeKitUiCompilerPlugin"
        displayName = "NativeKit composable UI compiler"
        description = "K2 composition group instrumentation for NativeKit UI"
    }
    plugins.create("nativeKitApplication") {
        id = "com.mcal.nativekit.application"
        implementationClass = "com.mcal.nativekit.gradle.NativeKitApplicationPlugin"
        displayName = "NativeKit application"
        description = "Native Android launcher and packaged NativeKit runtime for commonMain applications"
    }
    plugins.create("nativeKitBrowser") {
        id = "com.mcal.nativekit.browser"
        implementationClass = "com.mcal.nativekit.gradle.NativeKitBrowserPlugin"
        displayName = "NativeKit browser application"
        description = "Kotlin/Wasm launcher, page and runtime resources for commonMain applications"
    }
    plugins.create("nativeKitDesktop") {
        id = "com.mcal.nativekit.desktop"
        implementationClass = "com.mcal.nativekit.gradle.NativeKitDesktopPlugin"
        displayName = "NativeKit desktop application"
        description = "Linux native launcher, system window and runtime packaging for commonMain applications"
    }
    plugins.create("nativeKitApple") {
        id = "com.mcal.nativekit.apple"
        implementationClass = "com.mcal.nativekit.gradle.NativeKitApplePlugin"
        displayName = "NativeKit Apple application"
        description = "Generated UIKit launcher and Apple app bundle tasks for commonMain applications"
    }
}
val pluginVersion = tasks.register<WriteProperties>("writeNativeKitVersion") {
    destinationFile.set(layout.buildDirectory.file("generated/plugin-version/nativekit-version.properties"))
    property("version", project.version.toString())
}
tasks.processResources {
    from(rootProject.file("runtime/native-artifacts.properties")) { rename { "nativekit-runtime.properties" } }
    from(pluginVersion.flatMap { it.destinationFile })
    from(rootProject.file("platform/src/androidHost/java")) { into("nativekit/android") }
    from(rootProject.file("ui/src/androidHost/java")) { into("nativekit/android") }
    from(rootProject.file("webview/src/androidHost/java")) { into("nativekit/android") }
    from(rootProject.file("storage/src/androidHost/java")) { into("nativekit/android") }
    from(rootProject.file("storage/src/androidHost/resources")) { into("nativekit/android-storage") }
    from(rootProject.file("webview/native/exports.txt")) { into("nativekit/webview") }
}
fun selectedAndroidHostTestJar(): File {
    check(providers.gradleProperty("androidHostTests").orNull == "true") { "Enable -PandroidHostTests=true for the Android SDK host gate" }
    val supplied=providers.gradleProperty("androidHostTestJar").orNull ?: error("Set -PandroidHostTestJar=/absolute/path/to/platforms/android-35-or-newer/android.jar")
    val jar=File(supplied)
    check(jar.isAbsolute && jar.isFile && jar.name=="android.jar") { "androidHostTestJar must be an absolute path to an installed SDK android.jar" }
    return jar.canonicalFile
}
tasks.test {
    // ProjectBuilder retains Kotlin/AGP models; release each class before starting the next one.
    maxParallelForks = 1
    forkEvery = 1L
    maxHeapSize = "512m"
    jvmArgs("-XX:MaxMetaspaceSize=256m", "-XX:ActiveProcessorCount=2")
    systemProperty("nativekit.sourceRoot", rootProject.projectDir.absolutePath)
    systemProperty("nativekit.testKitDir", layout.buildDirectory.dir("test-kit").get().asFile.absolutePath)
    if(providers.gradleProperty("androidHostTests").orNull == "true") {
        outputs.upToDateWhen { false }
        doFirst { systemProperty("nativekit.androidHostTestJar",selectedAndroidHostTestJar().absolutePath) }
    } else exclude("**/AndroidHostCompileGateTest*")
}

tasks.register<Test>("androidHostCompileTest") {
    group = "verification"
    description = "Compile the generated Android host against an explicitly supplied installed SDK android.jar"
    dependsOn(tasks.testClasses)
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter { includeTestsMatching("com.mcal.nativekit.gradle.AndroidHostCompileGateTest") }
    maxParallelForks = 1; forkEvery = 1L; maxHeapSize = "512m"
    jvmArgs("-XX:MaxMetaspaceSize=256m", "-XX:ActiveProcessorCount=2")
    outputs.upToDateWhen { false }
    systemProperty("nativekit.sourceRoot", rootProject.projectDir.absolutePath)
    doFirst {
        systemProperty("nativekit.androidHostTestJar",selectedAndroidHostTestJar().absolutePath)
    }
}
