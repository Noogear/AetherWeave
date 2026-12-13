plugins {
    `maven-publish`
}

dependencies {
    compileOnlyApi(libs.paper.api)
    api("com.aether:aether-math:1.0.0")
    api("com.aether:aether-action:1.0.0")
    api("com.aether:aether-config:1.0.0")
    compileOnlyApi(libs.jetbrains.annotations)

    testImplementation(libs.paper.api)
    testImplementation(libs.caffeine)
    testImplementation(libs.snakeyaml)
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
        }
    }
}
