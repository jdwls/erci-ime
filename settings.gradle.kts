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
    }
}

rootProject.name = "erci-ime"
include(":app-mobile")
include(":core-engine")
include(":asr")
include(":core-protocol")
include(":core-account-link")
include(":app-desktop")
