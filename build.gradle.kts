// Top-level build file
plugins {
    alias(libs.plugins.android.application) apply false
    // A-223: no kotlin-android alias. AGP 9 has built-in Kotlin, and applying
    // that plugin would collide with it; the app gets Kotlin from the compose
    // plugin still on the classpath.
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.chaquopy) apply false
}
