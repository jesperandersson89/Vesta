plugins {
    alias(libs.plugins.android.application) apply false
    // Declared (not applied) so the Kotlin Gradle plugin that AGP's built-in Kotlin uses is this version.
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
}
