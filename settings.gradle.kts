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
        mavenCentral()
        // For local AARs in app/libs
        flatDir {
            dirs("app/libs")
        }
    }
}

rootProject.name = "VpnAggregator"
include(":app")
