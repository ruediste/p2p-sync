pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "p2p-sync-android"

include(":app")
// The sources are shared with the desktop, which builds them using Maven
include(":core")
project(":core").projectDir = file("../core")
