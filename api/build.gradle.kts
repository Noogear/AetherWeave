plugins {
    id("com.aether.library")
}

dependencies {
    compileOnlyApi(libs.paper.api)
    api(libs.aether.math)
    api(libs.aether.runtime)
    api(libs.aether.action)
    api(libs.aether.config)
    compileOnlyApi(libs.jetbrains.annotations)

    testImplementation(libs.paper.api)
    testImplementation(libs.caffeine)
    testImplementation(libs.snakeyaml)
}
