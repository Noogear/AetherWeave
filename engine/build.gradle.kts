plugins {
    id("com.aether.java25")
}

dependencies {
    api(project(":api"))
    compileOnly(libs.paper.api)
    compileOnly(libs.aether.runtime)
    compileOnly(libs.aether.text)
    compileOnly(libs.aether.item)
    compileOnly(libs.aether.packet)
    compileOnly(libs.aether.protection)
    compileOnly(libs.aether.trigger)
    compileOnly(libs.aether.advancement)
    compileOnly(libs.packetevents.spigot)
    compileOnly(libs.fastutil)
    compileOnly(libs.caffeine)
    compileOnly(libs.gson)
    compileOnly(libs.snakeyaml)

    testImplementation(libs.paper.api)
    testImplementation(libs.aether.runtime)
    testImplementation(libs.aether.text)
    testImplementation(libs.aether.item)
    testImplementation(libs.aether.packet)
    testImplementation(libs.aether.protection)
    testImplementation(libs.aether.trigger)
    testImplementation(libs.aether.advancement)
    testImplementation(libs.packetevents.spigot)
    testImplementation(libs.fastutil)
    testImplementation(libs.caffeine)
    testImplementation(libs.gson)
    testImplementation(libs.snakeyaml)
}
