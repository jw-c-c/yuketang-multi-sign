pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        if (providers.environmentVariable("GITHUB_ACTIONS").orNull == "true") {
            // GitHub runners can be rate-limited when resolving these JVM test dependencies.
            maven("https://maven-central.storage-download.googleapis.com/maven2/") {
                name = "GoogleHostedMavenCentralForTests"
                content {
                    includeModule("junit", "junit")
                    includeGroup("org.hamcrest")
                    includeModule("org.json", "json")
                }
            }
        }
        mavenCentral()
    }
}

rootProject.name = "YuketangMultiSign"
include(":app")

