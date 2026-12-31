plugins {
    alias(libs.plugins.application)
    alias(libs.plugins.android)
    alias(libs.plugins.compose)
}
android {
    namespace = "io.github.vexato.sample"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "io.github.vexato.sample"
        minSdk = 26
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 1
        versionName = "0.1.0-SNAPSHOT"
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies {
    implementation(project(":sdk"))
    implementation(platform(libs.bom))
    implementation(libs.activity)
    implementation(libs.viewmodel)
    implementation(libs.runtime)
    implementation(libs.material)
    androidTestImplementation(platform(libs.bom))
    androidTestImplementation(libs.uiTest)
    androidTestImplementation(libs.androidJunit)
    androidTestImplementation(libs.runner)
}

kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
