plugins {
    id("com.aether.java25")
}

dependencies {
    api(project(":api"))
    compileOnly(libs.paper.api)
    testImplementation(libs.paper.api)
}

val generateDefaultsManifest by tasks.registering {
    val srcDir = file("src/main/resources/defaults")
    val outFile = layout.buildDirectory.file("generated-resources/defaults/manifest.txt")
    inputs.dir(srcDir)
    outputs.file(outFile)
    doLast {
        val list = if (srcDir.exists()) {
            srcDir.walkTopDown()
                .filter { it.isFile && (it.extension == "yml" || it.extension == "yaml") }
                .map { it.relativeTo(srcDir).invariantSeparatorsPath }
                .sorted()
                .toList()
        } else {
            emptyList()
        }
        val target = outFile.get().asFile
        target.parentFile.mkdirs()
        target.writeText(list.joinToString("\n") + "\n", Charsets.UTF_8)
    }
}

sourceSets.main {
    resources.srcDir(layout.buildDirectory.dir("generated-resources"))
}

tasks.named("processResources") {
    dependsOn(generateDefaultsManifest)
}
