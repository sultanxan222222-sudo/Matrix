plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "org.matrixvpn"
    compileSdk = 36
    androidResources {
        // The bundled quantized model is already compressed; avoid wasting CPU
        // recompressing 425 MiB during APK build and first-launch asset reads.
        noCompress += listOf("bin")
    }
    ndkVersion = "27.2.12479018"
    // Declare the native library directory explicitly: CI builds OpenVPN 3,
    // OpenCL and HEV outside Gradle and stages their ARM64 .so files here.
    sourceSets {
        getByName("main") {
            jniLibs.setSrcDirs(listOf(file("$projectDir/src/main/jniLibs")))
            // Use an absolute module-local path so externally built ARM64 libraries
            // are included regardless of Gradle source-set working-directory rules.
        }
    }
    packaging {
        jniLibs {
            // HEV is also transitively present in the tunnel dependency. Keep the
            // locally built, pinned 2.17.0 engine as the authoritative copy.
            pickFirsts += setOf("**/libhev-socks5-tunnel.so")
            // Preserve the two locally built native engines intact. AGP's
            // debug-symbol stripping can otherwise drop these externally staged
            // libraries from the packaged APK on some NDK/AGP combinations.
            keepDebugSymbols += setOf(
                "**/libmatrix_openvpn.so",
                "**/libOpenCL.so"
            )
        }
    }
    defaultConfig {
        applicationId = "org.matrixvpn"
        minSdk = 26
        targetSdk = 35
        versionCode = 24
        versionName = "0.9.0"
        ndk { abiFilters += listOf("arm64-v8a") }
        externalNativeBuild {
            cmake { arguments += listOf("-DANDROID_STL=c++_shared") }
        }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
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
    // Embeddable AmneziaWG tunnel library; supports AWG configuration extensions
    // while retaining the WireGuard Android backend/config API used by MATRIX.
    implementation("com.zaneschepke:amneziawg-android:2.3.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
