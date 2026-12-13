pluginManagement {
    val lib = listOf(file(".ci-aetherlib"), file("../.ci-aetherlib"), file("../AetherLib"))
        .first { it.resolve("build-logic/settings.gradle.kts").isFile }
    includeBuild(lib.resolve("build-logic"))
    settings.extra["aetherLibDir"] = lib
}

rootProject.name = "AetherWeave"

val aetherLibDir = extra["aetherLibDir"] as File
dependencyResolutionManagement {
    versionCatalogs {
        create("libs") {
            from(files(aetherLibDir.resolve("gradle/libs.versions.toml")))
        }
    }
}

include("api", "engine", "content", "plugin")
includeBuild(aetherLibDir)
