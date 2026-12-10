import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
}

fun loadOptionalProps(file: File): Properties {
    val props = Properties()
    if (file.isFile) {
        file.inputStream().use { props.load(it) }
    }
    return props
}

val localProps = loadOptionalProps(rootProject.file("local.properties"))
val signingPropsFile = listOf(
    rootProject.file("signing.properties"),
    File(rootProject.projectDir.parentFile, ".signing/signing.properties")
).firstOrNull { it.isFile } ?: rootProject.file("signing.properties")
val signingProps = loadOptionalProps(signingPropsFile)

fun resolveSigningProp(key: String): String? {
    return listOf(
        System.getenv(key),
        project.findProperty(key) as String?,
        localProps.getProperty(key),
        signingProps.getProperty(key)
    ).firstOrNull { !it.isNullOrBlank() }
}

android {
    namespace = "com.example.ccamera"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.samsung.android.ruler"
        minSdk = 26
        targetSdk = 35
        versionCode = 350
        versionName = "3.5.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            val ksPath = resolveSigningProp("VCAM_KEYSTORE_PATH")
            if (!ksPath.isNullOrBlank()) {
                storeFile = File(ksPath)
                storePassword = resolveSigningProp("VCAM_KEYSTORE_PASSWORD")
                keyAlias = resolveSigningProp("VCAM_KEY_ALIAS")
                keyPassword = resolveSigningProp("VCAM_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val hasReleaseKeystore = !resolveSigningProp("VCAM_KEYSTORE_PATH").isNullOrBlank()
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
