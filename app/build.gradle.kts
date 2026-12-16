plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.raymondzook.parakeetdictation"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.raymondzook.parakeetdictation"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            // Debug signing so the CI-built APK installs directly (sideload).
            signingConfig = signingConfigs.getByName("debug")
            // No minification: R8 must never rename/strip JNI entry points.
            isMinifyEnabled = false
            isShrinkResources = false
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt"
            )
        }
    }
}

dependencies {
    // sherpa-onnx AAR is downloaded by CI into app/libs/ (see .github/workflows/build.yml).
    implementation(files("libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar"))
    // Only for extracting the .tar.bz2 model archive on first run.
    implementation("org.apache.commons:commons-compress:1.27.1")
}
