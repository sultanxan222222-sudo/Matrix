import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val matrixStoreBase64 = System.getenv("MATRIX_KEYSTORE_BASE64")
val matrixStorePassword = System.getenv("MATRIX_KEYSTORE_PASSWORD")
val matrixKeyAlias = System.getenv("MATRIX_KEY_ALIAS")
val matrixKeyPassword = System.getenv("MATRIX_KEY_PASSWORD")
val matrixSigningConfigured = listOf(
    matrixStoreBase64, matrixStorePassword, matrixKeyAlias, matrixKeyPassword
).all { !it.isNullOrBlank() }
val matrixReleaseStore = rootProject.file("matrix-release.keystore")
if (matrixSigningConfigured && !matrixReleaseStore.exists()) {
    matrixReleaseStore.writeBytes(Base64.getDecoder().decode(matrixStoreBase64))
}

android {
    namespace = "org.matrixvpn"
    // Compile against SDK 36 for current AndroidX metadata; targetSdk remains 28 for TCL Android 9.
    compileSdk = 36

    defaultConfig {
        applicationId = "org.matrixvpn.tv"
        minSdk = 26
        targetSdk = 28
        versionCode = 27
        versionName = "0.9.2-tcl-tv-lite"
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // The full Garlic AI implementation is deliberately excluded from the TCL TV Lite APK.
    // The small compatibility bridge lives outside org/matrixvpn/ai so it remains compiled.
    sourceSets {
        getByName("main") {
            java.filter.exclude("org/matrixvpn/ai/**")
        }
        getByName("test") {
            java.exclude("org/matrixvpn/ai/**")
        }
    }

    signingConfigs {
        if (matrixSigningConfigured) {
            create("release") {
                storeFile = matrixReleaseStore
                storePassword = matrixStorePassword
                keyAlias = matrixKeyAlias
                keyPassword = matrixKeyPassword
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            if (matrixSigningConfigured) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("com.zaneschepke:amneziawg-android:2.3.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
