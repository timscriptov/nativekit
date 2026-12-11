pluginManagement {
    repositories { mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        ivy("https://nodejs.org/dist") {
            name = "Node distributions"
            patternLayout { artifact("v[revision]/[artifact](-v[revision]-[classifier]).[ext]") }
            metadataSources { artifact() }
            content { includeModule("org.nodejs", "node") }
        }
        ivy("https://github.com/yarnpkg/yarn/releases/download") {
            name = "Yarn distributions"
            patternLayout { artifact("v[revision]/[artifact](-v[revision]).[ext]") }
            metadataSources { artifact() }
            content { includeModule("com.yarnpkg", "yarn") }
        }
    }
}
rootProject.name = "nativekit"
include(":di", ":viewmodel", ":navigation", ":ui", ":emoji", ":markdown", ":localization")
val targets = providers.gradleProperty("devTarget").orElse("linuxX64").get().split(',').map(String::trim)
if ("wasmJs" in targets || "all" in targets) include(":browser")
include(":lifecycle", ":savedstate")
include(":rhi")
include(":text")

include(":input")

include(":webview")

include(":image-editor")

include(":runtime")

include(":capture")

include(":qr")
include(":io")
include(":runtime-core")
include(":zip")
include(":ui-renderer", ":platform", ":gradle-plugin")
include(":ui-compiler")
include(":net")
include(":audio")
include(":media")
include(":webrtc")
include(":assets", ":image", ":image-ui", ":paging", ":storage", ":devtools", ":math")

include(":ui-api-contract")
project(":ui-api-contract").projectDir = file("verification/ui-api-contract")
