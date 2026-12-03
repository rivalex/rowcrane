plugins {
    // Resolves and downloads the JDK toolchain (25) automatically when it is not installed locally.
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "rowcrane"

include(
    "engine-core",
    "engine-mysql",
    "engine-postgres",
    "plugin",
)
