plugins {
    id("java")
    id("org.jetbrains.intellij.platform") version "2.5.0"
}

group = "dev.localagent"
version = "0.1.0"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        // Build against IntelliJ IDEA 2024.2; the plugin also runs on newer IDEs and other JetBrains IDEs (see plugin.xml).
        intellijIdeaCommunity("2024.2.4")
        bundledPlugin("org.jetbrains.plugins.terminal")
    }
}

intellijPlatform {
    pluginConfiguration {
        ideaVersion {
            sinceBuild = "242"
            untilBuild = provider { null } // no upper bound
        }
    }
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

tasks {
    // no settings pages that need a searchable-options index
    buildSearchableOptions {
        enabled = false
    }
    // the plain-Java core smoke test (no IDE needed):  ./gradlew coreTest
    register<JavaExec>("coreTest") {
        group = "verification"
        description = "Runs the IDE-independent core tests against a fake Ollama server"
        classpath = sourceSets["main"].output + sourceSets["test"].output
        mainClass.set("dev.localagent.core.CoreSmokeTest")
        dependsOn("testClasses")
    }
}
