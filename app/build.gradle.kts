plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.spotifyautomation.bot"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.spotifyautomation.bot"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // WebSocket / device identity — override in `local.properties` or release signing if needed.
        buildConfigField("String", "BACKEND_WS_HOST", "\"192.168.100.217\"")
        buildConfigField("int", "BACKEND_WS_PORT", "8000")
        buildConfigField("String", "WS_DEVICE_ID", "\"192.168.1.47:44351\"")
        buildConfigField("String", "DEVICE_SHARED_SECRET", "\"changeme\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    buildFeatures {
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}