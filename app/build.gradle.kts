plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "pl.malcerz.acestep"
    compileSdk = 36

    defaultConfig {
        applicationId = "pl.malcerz.acestep"
        // uses-native-library (dostęp do libcdsprpc.so, czyli do NPU) działa od Androida 12.
        minSdk = 31
        targetSdk = 36
        versionCode = 10
        versionName = "0.6.0"
        ndk { abiFilters += "arm64-v8a" }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Podpis z sekretów GitHub Actions (te same nazwy co w AndroidBrama); lokalnie, bez nich, klucz debug.
    val keystorePath = System.getenv("KEYSTORE_FILE")
    val hasSigningKey = !keystorePath.isNullOrBlank() && file(keystorePath).exists()
    if (hasSigningKey) {
        signingConfigs {
            create("shared") {
                storeFile = file(keystorePath!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // Testy na emulatorze z atrapą silnika (native/stub).
            ndk { abiFilters += "x86_64" }
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName(if (hasSigningKey) "shared" else "debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        jniLibs {
            // FastRPC czyta biblioteki DSP z dysku, więc muszą być rozpakowane z APK.
            useLegacyPackaging = true
            // To ELF-y dla Hexagona; strip z NDK ich nie rozumie.
            keepDebugSymbols += "**/libggml-htp-*.so"
        }
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.kotlinx.coroutines.android)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
