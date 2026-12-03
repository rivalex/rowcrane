plugins {
    alias(libs.plugins.kotlin.jvm)
}

repositories {
    mavenCentral()
}

kotlin {
    jvmToolchain(25)
    // Every declaration must state its visibility: engine-postgres is a public API for the plugin and the CLI.
    explicitApi()
}

dependencies {
    // The Kotlin stdlib comes through engine-core.
    api(project(":engine-core"))
    implementation(libs.postgresql.jdbc)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(platform(libs.testcontainers.bom))
    testImplementation(libs.testcontainers.postgresql)
    testImplementation(libs.testcontainers.junit.jupiter)
    testImplementation(libs.bcpkix.jdk18on)
    testImplementation(libs.bcprov.jdk18on)
    testRuntimeOnly(libs.junit.platform.launcher)
    testRuntimeOnly(libs.slf4j.simple)
}

tasks.test {
    useJUnitPlatform()
}
