plugins {
    id("com.aether.plugin")
}

dependencies {
    annotationProcessor(libs.aether.database.apt)

    implementation(project(":api"))
    implementation(project(":engine"))
    implementation(project(":content"))

    compileOnly(platform(libs.aether.bom))
    compileOnly(libs.aether.kernel)
    compileOnly(libs.aether.math)
    compileOnly(libs.aether.action)
    compileOnly(libs.aether.config)
    compileOnly(libs.aether.runtime)
    compileOnly(libs.aether.text)
    compileOnly(libs.aether.item)
    compileOnly(libs.aether.gui)
    compileOnly(libs.sparrow.ui)
    testRuntimeOnly(libs.sparrow.ui)
    compileOnly(libs.aether.dialog)
    compileOnly(libs.aether.packet)
    compileOnly(libs.aether.trigger)
    compileOnly(libs.aether.objective)
    compileOnly(libs.aether.advancement)
    compileOnly(libs.aether.protection)
    compileOnly(libs.aether.database)
    compileOnly(libs.aether.command)
    compileOnly(libs.aether.economy)
    compileOnly(libs.aether.extension)

    compileOnly(libs.paper.api)
    compileOnly(libs.packetevents.spigot)
    compileOnly(libs.fastutil)
    compileOnly(libs.caffeine)
    compileOnly(libs.gson)
    compileOnly(libs.snakeyaml)

    testImplementation(platform(libs.aether.bom))
    testImplementation(libs.aether.kernel)
    testImplementation(libs.aether.math)
    testImplementation(libs.aether.action)
    testImplementation(libs.aether.config)
    testImplementation(libs.aether.runtime)
    testImplementation(libs.aether.text)
    testImplementation(libs.aether.item)
    testImplementation(libs.aether.gui)
    testImplementation(libs.aether.dialog)
    testImplementation(libs.aether.packet)
    testImplementation(libs.aether.trigger)
    testImplementation(libs.aether.objective)
    testImplementation(libs.aether.advancement)
    testImplementation(libs.aether.protection)
    testImplementation(libs.aether.database)
    testImplementation(libs.aether.command)
    testImplementation(libs.aether.extension)
    testImplementation(libs.paper.api)
    testImplementation(libs.packetevents.spigot)
    testImplementation(libs.netty.buffer)
    testImplementation(libs.fastutil)
    testImplementation(libs.caffeine)
    testImplementation(libs.gson)
    testImplementation(libs.snakeyaml)
    testImplementation(libs.hikaricp)
    testImplementation(libs.sqlite.jdbc)
}

aetherPlugin {
    pluginName.set("AetherWeave")
    bundleProjects.set(listOf(":api", ":engine", ":content"))
}

tasks.register<JavaExec>("exportStudioSchema") {
    group = "aether"
    description = "Exports SSOT weaveSchema.json from AetherWeave Java descriptors into AetherStudio"
    dependsOn("testClasses")
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.aether.weave.plugin.studio.StudioSchemaExportMain")
    args(rootProject.projectDir.parentFile.resolve("AetherStudio/src/generated/weaveSchema.json").absolutePath)
}
