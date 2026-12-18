// The Android instrument of the player comparison (#692): one app that plays the same clip through
// Media3 and through KitePlayer. scripts/comparison-android.sh builds it, installs it and runs it.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "comparison-android"

dependencyResolutionManagement {
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
    repositories {
        // With -PverificationRepository, KitePlayer comes only from the staged copy of this
        // checkout. Without it, KitePlayer comes from Maven Central, at -PkiteplayerVersion.
        providers.gradleProperty("verificationRepository").orNull?.let { staged ->
            exclusiveContent {
                forRepository { maven { name = "verification"; url = uri(staged) } }
                filter { includeModuleByRegex("io\\.github\\.yuroyami", "kiteplayer.*") }
            }
        }
        google()
        mavenCentral()
    }
}

include(":app")
