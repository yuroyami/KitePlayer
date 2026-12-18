plugins {
    // Puts Kotlin 2.5.0 on the root classloader, where AGP's built-in Kotlin picks it up. Without
    // it, AGP compiles with its own older Kotlin, which cannot read the KitePlayer libraries.
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.android.application) apply false
}
