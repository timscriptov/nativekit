plugins {
    kotlin("jvm")
    `maven-publish`
}

kotlin { jvmToolchain(17) }
dependencies {
    compileOnly("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.4.21")
    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.4.21")
}

publishing {
    publications.create<MavenPublication>("compiler") { from(components["java"]) }
}

tasks.test {
    dependsOn(tasks.jar)
    systemProperty("nativekit.ui.compiler.jar", tasks.jar.flatMap { it.archiveFile }.get().asFile.absolutePath)
}
