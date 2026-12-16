plugins {
    id("java")
    id("org.jetbrains.kotlin.jvm") version "2.1.0"
    id("org.jetbrains.intellij.platform") version "2.10.4"
}

fun extractReleasedChangeNotes(changelog: String, version: String): String {
    val sectionPattern = Regex(
        pattern = """(?ms)^## \[${Regex.escape(version)}\](?: - [^\r\n]*)?\r?\n(.*?)(?=^## \[|\z)""",
    )
    return sectionPattern.find(changelog)?.groupValues?.get(1)?.trim().orEmpty()
}

group = "com.ashotn"
val pluginVersion = providers.gradleProperty("pluginVersion").get()
val isCiBuild = providers.environmentVariable("CI")
    .map { it.equals("true", ignoreCase = true) }
    .orElse(false)
    .get()
val isReleaseBuild = providers.environmentVariable("GITHUB_REF_TYPE")
    .map { it == "tag" }
    .orElse(false)
    .get()
val githubSha = providers.environmentVariable("GITHUB_SHA").orNull

version = when {
    isReleaseBuild -> pluginVersion
    isCiBuild && githubSha != null -> "$pluginVersion-${githubSha.takeLast(7)}"
    isCiBuild -> pluginVersion
    else -> "$pluginVersion-local"
}

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        intellijIdea("2025.3.3")
        pluginVerifier()
        bundledPlugin("org.jetbrains.plugins.terminal")
        bundledModule("intellij.platform.vcs.impl")
        compatiblePlugin("com.intellij.mcpServer")
    }

    implementation("com.fasterxml.jackson.core:jackson-core:2.23.0")

    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    intellijPlatform {
        testFramework(org.jetbrains.intellij.platform.gradle.TestFrameworkType.Platform)
    }
}

intellijPlatform {
    instrumentCode = false

    pluginConfiguration {
        id = "com.ashotn.opencode-relay"
        name = "OpenCode Relay"
        version = project.version.toString()
        changeNotes = providers
            .fileContents(layout.projectDirectory.file("CHANGELOG.md"))
            .asText
            .map { changelog -> extractReleasedChangeNotes(changelog, pluginVersion) }

        vendor {
            name = "Ashot Nazaryan"
        }

        ideaVersion {
            sinceBuild = "253"
            untilBuild = provider { null }
        }
    }

    pluginVerification {
        ides {
            create(org.jetbrains.intellij.platform.gradle.IntelliJPlatformType.IntellijIdea, "2025.3.3")
        }
    }

    signing {
        // Configure signing for production releases
    }

    publishing {
        // Configure publishing to JetBrains Marketplace
    }
}

val idea262Home = providers.gradleProperty("idea262Home")
    .orElse(providers.environmentVariable("IDEA_262_HOME"))
    .orElse(providers.provider {
        "${System.getProperty("user.home")}/.local/share/JetBrains/Toolbox/apps/intellij-idea"
    })

val runIde262 by intellijPlatformTesting.runIde.registering {
    localPath = layout.dir(idea262Home.map(::file))
    sandboxDirectory = layout.buildDirectory.dir("idea-sandbox-262")

    task {
        description = "Runs the plugin in a local IntelliJ IDEA 2026.2 sandbox."
    }
}

tasks {
    processResources {
        filesMatching("opencode-relay/plugin.properties") {
            expand("pluginVersion" to project.version.toString())
        }
    }

}

kotlin {
    jvmToolchain(21)
}
