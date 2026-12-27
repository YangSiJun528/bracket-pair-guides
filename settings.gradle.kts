import org.jetbrains.intellij.platform.gradle.extensions.intellijPlatform

rootProject.name = "bracket-pair-guides"

include("analysis-model", "analysis-core", "editor-ui", "analysis-runtime", "plugin", "benchmarks")
includeBuild("build-logic")

pluginManagement {
    plugins {
        id("com.diffplug.spotless") version "8.12.0"
        id("org.jetbrains.kotlin.jvm") version "2.3.21"
        id("me.champeau.jmh") version "0.7.4"
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
    id("org.jetbrains.intellij.platform.settings") version "2.19.0"
}

@Suppress("UnstableApiUsage")
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        // Keep automatic Verifier updates without querying Maven Central for its version list (#140).
        exclusiveContent {
            forRepository {
                maven("https://packages.jetbrains.team/maven/p/intellij-plugin-verifier/intellij-plugin-verifier")
            }
            filter { includeModule("org.jetbrains.intellij.plugins", "verifier-cli") }
        }
        intellijPlatform {
            defaultRepositories()
        }
    }
}
