plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.spinoverlay"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.spinoverlay"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "2.0"

        // OpenCV ships a native library per ABI; phones are arm64 (or old 32-bit arm).
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("com.google.android.material:material:1.11.0")

    // Image processing and template tracking (runs fully on-device).
    implementation("org.opencv:opencv:4.9.0")

    testImplementation("junit:junit:4.13.2")
}
