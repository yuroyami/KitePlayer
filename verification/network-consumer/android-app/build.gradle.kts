plugins {
    alias(libs.plugins.android.application)
}

val stagedVersion = providers.gradleProperty("kiteplayerVersion").get()
val withNetwork = providers.gradleProperty("withNetwork").orElse("false").map { it.toBoolean() }
layout.buildDirectory.set(rootProject.layout.projectDirectory.dir(
    "build/" + (if (withNetwork.get()) "with-network" else "without-network") + "/android-app",
))

android {
    namespace = "io.github.yuroyami.kiteplayer.verification.network"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "io.github.yuroyami.kiteplayer.verification.network"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "probe"
    }
    buildTypes {
        release {
            isDebuggable = false
            isMinifyEnabled = true
            // A local install key does not disable R8; debuggable remains false.
            signingConfig = signingConfigs.getByName("debug")
            // AGP refuses proguard-android.txt, so the build with no optimisation adds the flag itself.
            // R8 then leaves the ServiceLoader lookup in the code, and the names must be right (#1231).
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            if (providers.gradleProperty("dontOptimize").orElse("false").get().toBoolean()) {
                proguardFiles("dont-optimize.pro")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    // AGP 9 tracks Kotlin directories separately from its Java-only source filter.
    sourceSets.getByName("main").kotlin.srcDir(rootProject.layout.projectDirectory.dir("src/commonMain/kotlin"))
    // The network build adds the manifest entries of kiteplayer-network, which its Android archive does not carry.
    if (withNetwork.get()) sourceSets.getByName("release").manifest.srcFile("src/network/AndroidManifest.xml")
}

dependencies {
    // The exact same core-only source is shrunk with and without the optional artifact.
    implementation("io.github.yuroyami:kiteplayer-core:$stagedVersion")
    if (withNetwork.get()) {
        implementation("io.github.yuroyami:kiteplayer-network:$stagedVersion")
    }
}
