pluginManagement {
    repositories {
        if (providers.gradleProperty("recallUseMirrors").orNull == "true") {
            maven("https://maven.aliyun.com/repository/gradle-plugin")
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/central")
        } else {
            google()
            // Kotlin publishes distinct marker POMs to the Portal and Central.
            // Resolve plugin markers from the Portal, matching the existing checksums.
            gradlePluginPortal {
                content { includeModuleByRegex(".*", ".*\\.gradle\\.plugin") }
            }
            mavenCentral()
        }
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (providers.gradleProperty("recallUseMirrors").orNull == "true") {
            maven("https://maven.aliyun.com/repository/google")
            maven("https://maven.aliyun.com/repository/central")
        } else {
            google()
        }
        mavenCentral()
    }
}

rootProject.name = "recall"

include(":core")
include(":app")
