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
    matrixReleaseStore.writeBytes(java.util.Base64.getDecoder().decode(matrixStoreBase64))
}
android {
    namespace = "org.matrixvpn"
    compileSdk = 35
    ndkVersion = "27.2.12479018"
    defaultConfig {
        applicationId = "org.matrixvpn.tv"
        minSdk = 26
        targetSdk = 28
        versionCode = 26
        versionName = "0.9.1-tcl-tv"
        // TCL Android 9 televisions may expose only the 32-bit ARM userspace.
        // Ship both ARM ABIs so PackageManager selects the compatible native payload.
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        externalNativeBuild {
            cmake { arguments += listOf("-DANDROID_STL=c++_shared") }
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}
dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    // Embedded AmneziaWG backend for supported ARM Android TV devices.
    implementation("com.zaneschepke:amneziawg-android:2.3.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
