import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) FileInputStream(keystorePropsFile).use { load(it) }
}

android {
    namespace = "com.batchdaddy"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.batchdaddy"
        minSdk = 26  // Android 8+ for NNAPI
        targetSdk = 35
        versionCode = 15
        versionName = "0.11.0"

        ndk {
            // Qwen native library ships arm64-v8a only.
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            if (!keystoreProps.isEmpty) {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            if (!keystoreProps.isEmpty) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    androidResources {
        // Keep the TFLite model uncompressed so NNAPI and the interpreter can
        // read it without an unpack step.
        noCompress += "tflite"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.15"
    }

    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    // Compose
    implementation("androidx.compose.ui:ui:1.7.5")
    implementation("androidx.compose.material3:material3:1.3.1")
    implementation("androidx.compose.ui:ui-tooling-preview:1.7.5")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    // REST (tracker API)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // TFLite + NNAPI delegate. 2.16.1 is the last 2.16.x release and includes
    // the NnApiDelegate.Options.setUseNnapiCpu toggle used for honest fallback.
    implementation("org.tensorflow:tensorflow-lite:2.16.1")

    // On-device OCR (bundled Latin model, works offline).
    implementation("com.google.mlkit:text-recognition:16.0.1")

    // JVM tests for the deterministic kernel, benchmark, and device report.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
