import org.gradle.api.artifacts.ProjectDependency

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

subprojects {
    apply(plugin = "java-library")

    extensions.configure<JavaPluginExtension> {
        toolchain {
            languageVersion.set(JavaLanguageVersion.of(25))
        }
    }

    dependencies {
        "compileOnly"(rootProject.libs.jetbrains.annotations)
        "testImplementation"(rootProject.libs.jetbrains.annotations)
        "testImplementation"(rootProject.libs.junit.jupiter)
        "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    }

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release.set(25)
        options.compilerArgs.addAll(listOf("-parameters", "-Xlint:unchecked", "-Xlint:deprecation"))
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
    }
}

fun checkNoForbiddenImports(srcDir: File, forbiddenPrefixes: List<String>, label: String) {
    if (!srcDir.exists()) return
    val violations = mutableListOf<String>()
    srcDir.walkTopDown().filter { it.isFile && it.extension == "java" }.forEach { file ->
        file.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("import ")) {
                val target = trimmed.removePrefix("import ").removePrefix("static ").trim().removeSuffix(";")
                if (forbiddenPrefixes.any { target.startsWith(it) }) {
                    violations.add("${file.relativeTo(rootDir)}:${idx + 1} -> $target")
                }
            }
        }
    }
    if (violations.isNotEmpty()) {
        throw GradleException("$label purity violation(s):\n" + violations.joinToString("\n"))
    }
}

val verifyApiPurity by tasks.registering {
    group = "verification"
    description = "Ensures :api does not depend on or import :engine, :content, or :plugin."
    doLast {
        val apiProj = project(":api")
        val forbiddenProjects = setOf(":engine", ":content", ":plugin")
        apiProj.configurations.forEach { cfg ->
            cfg.dependencies.withType(ProjectDependency::class.java).forEach { dep ->
                if (dep.path in forbiddenProjects) {
                    throw GradleException(":api must not depend on ${dep.path} (in ${cfg.name})")
                }
            }
        }
        checkNoForbiddenImports(
            apiProj.file("src/main/java"),
            listOf("com.aether.weave.engine.", "com.aether.weave.content.", "com.aether.weave.plugin."),
            ":api"
        )
    }
}

val verifyContentPurity by tasks.registering {
    group = "verification"
    description = "Ensures :content only depends on :api (dogfood SPI isolation) and contains zero custom recipe definitions."
    doLast {
        val contentProj = project(":content")
        val forbiddenProjects = setOf(":engine", ":plugin")
        contentProj.configurations.forEach { cfg ->
            cfg.dependencies.withType(ProjectDependency::class.java).forEach { dep ->
                if (dep.path in forbiddenProjects) {
                    throw GradleException(":content must only depend on :api, found ${dep.path} (in ${cfg.name})")
                }
            }
        }
        checkNoForbiddenImports(
            contentProj.file("src/main/java"),
            listOf("com.aether.weave.engine.", "com.aether.weave.plugin."),
            ":content"
        )
        val defaultsDir = contentProj.file("src/main/resources/defaults")
        if (defaultsDir.exists()) {
            val recipeKeyRegex = Regex("(?m)^\\s*(recipes|brewing)\\s*:")
            val recipeViolations = mutableListOf<String>()
            defaultsDir.walkTopDown().filter {
                it.isFile && (it.extension == "yml" || it.extension == "yaml")
                        && !it.relativeTo(defaultsDir).path.replace('\\', '/').startsWith("recipes/")
            }.forEach { file ->
                val text = file.readText(Charsets.UTF_8)
                if (recipeKeyRegex.containsMatchIn(text)) {
                    recipeViolations.add(file.relativeTo(rootDir).path)
                }
            }
            if (recipeViolations.isNotEmpty()) {
                throw GradleException("ADR-05 violation: recipe/brewing keys are prohibited in :content defaults: $recipeViolations")
            }
        }
    }
}

tasks.register("verifyPurity") {
    group = "verification"
    dependsOn(verifyApiPurity, verifyContentPurity)
}

project(":plugin").afterEvaluate {
    tasks.named("check") {
        dependsOn(verifyApiPurity, verifyContentPurity)
    }
}
