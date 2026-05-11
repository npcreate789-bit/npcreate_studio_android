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
        // Xposed API artifact (de.robv.android.xposed:api:82) only lives on
        // the original Xposed mirror; required compileOnly by the hook code.
        maven { url = uri("https://api.xposed.info/") }
    }
}

rootProject.name = "npcreate-studio-receiver"
include(":app")
