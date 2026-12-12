plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.kenadams.armeasure"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kenadams.armeasure"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
    // Google ARCore — motion tracking, plane detection, hit testing, depth API.
    implementation("com.google.ar:core:1.58.0")

    // AppCompat (MainActivity extends AppCompatActivity).
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.core:core-ktx:1.12.0")
    // Activity Results API for the camera permission flow.
    implementation("androidx.activity:activity-ktx:1.8.2")
}
