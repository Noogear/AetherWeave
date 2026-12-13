rootProject.name = "AetherWeave"

dependencyResolutionManagement {
    versionCatalogs {
        create("libs") {
            from(files("../AetherLib/gradle/libs.versions.toml"))
        }
    }
}

include("api", "engine", "content", "plugin")
includeBuild("../AetherLib")
