plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.ccamera"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.samsung.android.ruler"
        minSdk = 26
        targetSdk = 35
        versionCode = 330
        versionName = "3.3.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("VCAM_KEYSTORE_PATH") ?: (project.findProperty("VCAM_KEYSTORE_PATH") as String?)
            if (!ksPath.isNullOrBlank()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("VCAM_KEYSTORE_PASSWORD") ?: (project.findProperty("VCAM_KEYSTORE_PASSWORD") as String?)
                keyAlias = System.getenv("VCAM_KEY_ALIAS") ?: (project.findProperty("VCAM_KEY_ALIAS") as String?)
                keyPassword = System.getenv("VCAM_KEY_PASSWORD") ?: (project.findProperty("VCAM_KEY_PASSWORD") as String?)
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val hasReleaseKeystore = !System.getenv("VCAM_KEYSTORE_PATH").isNullOrBlank() ||
                !(project.findProperty("VCAM_KEYSTORE_PATH") as String?).isNullOrBlank()
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            } else {
                signingConfig = signingConfigs.getByName("debug")
            }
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
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.activity.ktx)

    // Coroutines
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)

    // NanoHTTPD REST Control Server
    implementation(libs.nanohttpd)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
