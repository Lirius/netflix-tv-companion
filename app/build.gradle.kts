plugins {
    id("com.android.application")
}

android {
    namespace = "com.z7x.netflixcompanion"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.z7x.netflixcompanion"
        minSdk = 26
        targetSdk = 28
        versionCode = 111
        versionName = "1.1.1"
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
        debug {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        // Sideloaded TV/projector utility intentionally targets API 28 so libmihomo.so execve works cleanly on Android 9-14
        disable.add("ExpiredTargetSdkVersion")
        checkReleaseBuilds = true
    }
}

dependencies {
    // Zero heavy external dependencies: 100% pure Android framework + native tunnel .so fetched at build time
}
