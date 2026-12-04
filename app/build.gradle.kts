plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.tivecs.pirecorder"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.tivecs.pirecorder"
        // Android 10 is the minimum: AudioPlaybackCapture (internal/app audio) needs API 29.
        minSdk = 29
        targetSdk = 35
        versionCode = 4
        versionName = "0.4.0"
    }

    signingConfigs {
        // Optional stable release key, supplied through environment variables (e.g. CI secrets).
        // Without them the release build is signed with the debug key so it can still be installed.
        val storeFilePath = System.getenv("PI_KEYSTORE_FILE")
        if (storeFilePath != null) {
            create("release") {
                storeFile = file(storeFilePath)
                storePassword = System.getenv("PI_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("PI_KEY_ALIAS")
                keyPassword = System.getenv("PI_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = false
    }

    packaging {
        resources.excludes += setOf("META-INF/**", "kotlin/**", "DebugProbesKt.bin")
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// No AndroidX / no third-party libraries on purpose: the app only uses platform APIs
// (MediaProjection, MediaCodec, MediaMuxer, AudioRecord) to stay small.
