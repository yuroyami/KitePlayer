// A release build, so both players run ahead-of-time compiled code. It is signed with the debug
// key only so that it installs; it is not minified, so nothing is removed from either player.
plugins {
    alias(libs.plugins.android.application)
}

val kiteplayerVersion = providers.gradleProperty("kiteplayerVersion").get()

android {
    namespace = "io.github.yuroyami.kiteplayer.comparison"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "io.github.yuroyami.kiteplayer.comparison"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1"
        ndk { abiFilters += listOf("arm64-v8a") }
        buildConfigField("String", "KITEPLAYER_VERSION", "\"$kiteplayerVersion\"")
    }
    buildFeatures { buildConfig = true }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    packaging { jniLibs { useLegacyPackaging = false } }
}

dependencies {
    implementation("io.github.yuroyami:kiteplayer:$kiteplayerVersion")
    implementation("io.github.yuroyami:kiteplayer-view-bindings:$kiteplayerVersion")
    implementation(libs.media3.exoplayer)
    implementation(libs.kotlinx.coroutines.android)
}
