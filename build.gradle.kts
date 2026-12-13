plugins {
    id("com.aether.java25") apply false
    id("com.aether.library") apply false
    id("com.aether.plugin") apply false
    id("com.aether.purity")
}

allprojects {
    group = rootProject.property("group").toString()
    version = rootProject.property("version").toString()

    repositories {
        mavenLocal()
        mavenCentral()
        maven("https://repo.papermc.io/repository/maven-public/")
        maven("https://repo.codemc.io/repository/maven-releases/")
        maven("https://repo.momirealms.net/releases/")
        maven("https://repo.momirealms.net/snapshots/")
        maven("https://repo.extendedclip.com/releases/")
    }
}

aetherPurity {
    forbiddenApiImportPrefixes.set(listOf("com.aether.weave.engine.", "com.aether.weave.content.", "com.aether.weave.plugin."))
    forbiddenContentImportPrefixes.set(listOf("com.aether.weave.engine.", "com.aether.weave.plugin."))
}

val verifyContentAdr05 by tasks.registering {
    group = "verification"
    description = "ADR-05: Ensures :content defaults contain zero recipe/brewing keys outside recipes/."
    doLast {
        val defaultsDir = project(":content").file("src/main/resources/defaults")
        if (!defaultsDir.exists()) return@doLast
        val recipeKeyRegex = Regex("(?m)^\\s*(recipes|brewing)\\s*:")
        val violations = mutableListOf<String>()
        defaultsDir.walkTopDown().filter {
            it.isFile && (it.extension == "yml" || it.extension == "yaml")
                    && !it.relativeTo(defaultsDir).path.replace('\\', '/').startsWith("recipes/")
        }.forEach { file ->
            if (recipeKeyRegex.containsMatchIn(file.readText(Charsets.UTF_8))) {
                violations.add(file.relativeTo(rootDir).path)
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException("ADR-05 violation: recipe/brewing keys are prohibited in :content defaults: $violations")
        }
    }
}

tasks.named("verifyPurity") {
    dependsOn(verifyContentAdr05)
}
