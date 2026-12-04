plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.riderlink.intercom"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.riderlink.intercom"
        minSdk = 29
        targetSdk = 35
        versionCode = 11
        versionName = "0.3.1"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // 64-bit ARM phones only: ONNX Runtime's native library is 34 MB per CPU type (docs/adr/0004).
        // On any other phone the model can't load and the speech detector uses its pitch rules.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    // Native Opus (spec B2): libopus built from src/main/cpp with the NDK.
    ndkVersion = "27.2.12479018"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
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

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        // Compress native libraries in the APK (ONNX Runtime: 34 MB raw); Android unpacks them at install.
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

base {
    archivesName.set("RiderLink-v${android.defaultConfig.versionName}")
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    // The music queue sheet uses RecyclerView directly (Material already brings this version in).
    implementation("androidx.recyclerview:recyclerview:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    // Opus voice codec, pure Java (no NDK). Phase 2 M1, see docs/adr/0002.
    implementation("io.github.jaredmdobson:concentus:1.0.2")

    // Silero VAD (assets/silero) runs on ONNX Runtime to tell a rider's voice from taps (docs/adr/0004).
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.31.1")
    testImplementation("junit:junit:4.13.2")
    // The same API on the desktop JVM, so unit tests can run Silero on recorded clips.
    testImplementation("com.microsoft.onnxruntime:onnxruntime:1.31.1")
}

// Unit tests run on the laptop's JVM: use the desktop ONNX Runtime there, not the Android one.
configurations.matching { it.name.contains("UnitTest") && it.name.endsWith("RuntimeClasspath") }.configureEach {
    exclude(group = "com.microsoft.onnxruntime", module = "onnxruntime-android")
}
