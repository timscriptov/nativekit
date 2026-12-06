pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal(); maven("https://jitpack.io") }
    resolutionStrategy.eachPlugin {
        if (requested.id.id == "com.mcal.nativekit.application") {
            useModule("com.github.timscriptov.nativekit:gradle-plugin:${requested.version}")
        }
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral(); maven("https://jitpack.io") }
}
rootProject.name = "nativekit-hello"
