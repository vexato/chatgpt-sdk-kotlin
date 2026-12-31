plugins {
    alias(libs.plugins.application) apply false
    alias(libs.plugins.library) apply false
    alias(libs.plugins.android) apply false
    alias(libs.plugins.compose) apply false
    alias(libs.plugins.serialization) apply false
    alias(libs.plugins.dokka) apply false
    alias(libs.plugins.spotless)
}
spotless {
    kotlin {
        target("sdk/src/**/*.kt", "sample/src/**/*.kt")
        ktfmt("0.59").kotlinlangStyle()
    }
}
