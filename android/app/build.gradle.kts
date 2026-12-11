plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
dependencies { implementation("io.github.jaredmdobson:concentus:1.0.2"); testImplementation("junit:junit:4.13.2") }
android {
    namespace = "app.audiolink"
    compileSdk = 34
    defaultConfig {
        applicationId = "app.audiolink"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.all { it.testLogging { showStandardStreams = true } } }
}
