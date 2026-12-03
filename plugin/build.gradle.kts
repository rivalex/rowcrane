import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.tasks.VerifyPluginTask
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.intellij.platform)
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

kotlin {
    jvmToolchain(25)

    compilerOptions {
        // No DefaultImpls or compatibility bridges: bridges to platform interface defaults appear as deprecated and experimental usages in the Plugin Verifier report.
        jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)
    }
}

dependencies {
    implementation(project(":engine-core")) {
        // The IDE provides the Kotlin stdlib at runtime.
        exclude(group = "org.jetbrains.kotlin")
    }
    implementation(project(":engine-postgres")) {
        // The IDE provides the Kotlin stdlib at runtime.
        exclude(group = "org.jetbrains.kotlin")
    }

    implementation(project(":engine-mysql")) {
        // The IDE provides the Kotlin stdlib at runtime.
        exclude(group = "org.jetbrains.kotlin")
    }

    implementation(libs.postgresql.jdbc)
    implementation(libs.mysql.connector.j) {
        // X DevAPI only: not used by the direct connection.
        exclude(group = "com.google.protobuf")
    }

    intellijPlatform {
        datagrip(providers.gradleProperty("platformVersion"))
        bundledPlugin("com.intellij.database")
    }
}

// The plugin version, readable at run time: written into the dump header as the producer.
val generatedVersionDir = layout.buildDirectory.dir("generated/rowcrane-version")
val writeVersionProperties by tasks.registering(WriteProperties::class) {
    destinationFile = generatedVersionDir.map { it.file("rowcrane-version.properties") }
    property("version", project.version.toString())
}

sourceSets.main {
    resources.srcDir(generatedVersionDir)
}

tasks.processResources {
    dependsOn(writeVersionProperties)
}

intellijPlatform {
    // Distribution zip and sandbox folder name (defaults to the Gradle module name, "plugin").
    projectName = "rowcrane"

    pluginConfiguration {
        id = "dev.rowcrane"
        name = "Rowcrane"
        version = project.version.toString()
        changeNotes = """
            <p>0.2.0</p>
            <ul>
              <li>Quick Compare: compares the tables with the same name in two databases, read-only. Same engine:
              row counts and the differing rows by primary key; different engines: row counts only. Filters,
              Compare Again and a masked CSV export.</li>
              <li>Settings: the values masked in the CSV exports are a list of rules in Settings &gt; Tools &gt;
              Rowcrane.</li>
              <li>Sync Data: the preview panes are divided by splitters and the summary gets more room.</li>
              <li>Structure (DDL) panel: objects without DDL of their own say to select a table, view or
              sequence.</li>
            </ul>
            <p>0.1.1</p>
            <ul>
              <li>Sync Data: a table with a foreign key to itself (a parent_id column) no longer stops the compare;
              its rows are written parents first and deleted children first.</li>
              <li>Sync Data: the CSV export masks passwords, tokens, 2FA secrets, credentials and sessions.</li>
              <li>Sync Data: the saved-profile notification shows the profile name as typed.</li>
            </ul>
            <p>0.1.0, first release.</p>
            <ul>
              <li>Sync Data: four-step wizard, preview, apply bound to the preview, saved sync profiles.</li>
              <li>Dump and Restore as wizards; restore checks before writing and backs up replaced tables.</li>
              <li>Structure (DDL) side panel; environment tags with colours.</li>
            </ul>
        """.trimIndent()

        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
            untilBuild = provider { null }
        }
    }

    pluginVerification {
        ides {
            create(IntelliJPlatformType.DataGrip, providers.gradleProperty("platformVersion"))
        }
        failureLevel = listOf(
            VerifyPluginTask.FailureLevel.COMPATIBILITY_PROBLEMS,
            VerifyPluginTask.FailureLevel.INTERNAL_API_USAGES,
            VerifyPluginTask.FailureLevel.INVALID_PLUGIN,
            VerifyPluginTask.FailureLevel.MISSING_DEPENDENCIES,
        )
    }
}
