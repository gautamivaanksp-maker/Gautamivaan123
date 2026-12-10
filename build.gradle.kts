plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.pocketbookstools.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.pocketbookstools.app"
        minSdk = 23
        targetSdk = 35
        versionCode = 11
        versionName = "2.5"
    }

    // FIX: Java aur Kotlin dono ko same JVM target (17) par set kiya
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.webkit:webkit:1.12.1")
}
