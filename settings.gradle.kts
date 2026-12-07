pluginManagement {
    repositories {
        if (System.getenv("ZD_CORE_ONLY") == null) google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        if (System.getenv("ZD_CORE_ONLY") == null) google()
        mavenCentral()
    }
}

rootProject.name = "zapretdroid"
include(":core")
// ZD_CORE_ONLY=1 builds/tests only the pure-Kotlin core (no Android SDK needed).
if (System.getenv("ZD_CORE_ONLY") == null) include(":app")
