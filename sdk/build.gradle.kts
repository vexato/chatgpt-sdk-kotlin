plugins {
    alias(libs.plugins.library)
    alias(libs.plugins.android)
    alias(libs.plugins.serialization)
    alias(libs.plugins.dokka)
    `maven-publish`
    signing
}
group = "io.github.vexato"
version = "0.1.0-SNAPSHOT"
android {
    namespace = "io.github.vexato.chatgpt"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    defaultConfig {
        minSdk = 26
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    publishing { singleVariant("release") { withSourcesJar() } }
}
kotlin { explicitApi() }
dependencies {
    api(libs.coroutines)
    implementation(libs.json)
    implementation(libs.browser)
    implementation(libs.okhttp)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    androidTestImplementation(libs.androidJunit)
    androidTestImplementation(libs.runner)
}
val docsJar = tasks.register<Jar>("docsJar") {
    dependsOn("dokkaGeneratePublicationHtml")
    from(layout.buildDirectory.dir("dokka/html"))
    archiveClassifier.set("javadoc")
}
afterEvaluate {
    val release = publishing.publications.create<MavenPublication>("release") {
        from(components["release"])
        artifactId = "chatgpt-sdk-kotlin"
        artifact(docsJar)
        pom {
            name.set("Independent Kotlin SDK for Sign in with ChatGPT")
            description.set("Android client for local, user-authorized integrations")
            url.set("https://github.com/vexato/chatgpt-sdk-kotlin")
            licenses { license {
                name.set("Apache License, Version 2.0")
                url.set("https://www.apache.org/licenses/LICENSE-2.0")
            } }
            developers { developer { id.set("vexato") } }
            scm {
                url.set("https://github.com/vexato/chatgpt-sdk-kotlin")
                connection.set("scm:git:https://github.com/vexato/chatgpt-sdk-kotlin.git")
            }
        }
    }
    if (providers.gradleProperty("signRelease").orNull == "true") {
        signing { useGpgCmd(); sign(release) }
    }
}

kotlin { compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
