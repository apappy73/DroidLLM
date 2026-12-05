plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.droidllm.app"
    compileSdk = 35

    // Pinned to the same NDK :engine:impl builds the native runtime with. AGP's
    // stripReleaseDebugSymbols task resolves `llvm-strip` from this NDK; without a version the
    // app module falls back to AGP's default NDK, which is not installed here, so the task finds
    // no strip tool and packages every merged .so with its debug sections intact.
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.droidllm.app"
        minSdk = 35
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"

        // v1 ships arm64-v8a only (docs/05-native-build.md §4); the native libs come from :engine:impl.
        ndk {
            abiFilters += "arm64-v8a"
        }

        // Splash licensing gate: when true, the splash asks the user to accept the Hugging Face and
        // ModelScope licensing terms before "Get started" unlocks. Flip to false to ship without the
        // gate; the acceptance it writes is simply not consulted.
        buildConfigField("boolean", "LICENSE_GATE", "true")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    signingConfigs {
        // There is no distribution key yet, so the release variant is signed with the local Android
        // debug keystore. That keeps `assembleRelease` installable and — because the certificate
        // matches the debug install — lets it upgrade in place instead of forcing the uninstall that
        // a new key would require (which would delete the downloaded models). Swap in a real
        // keystore before anything is published.
        create("release") {
            storeFile = File(System.getProperty("user.home"), ".android/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            // "Stripped down" release: R8 shrinks/obfuscates the code and resource shrinking drops
            // unused resources; the pinned NDK already strips native debug symbols. Keep rules for
            // the JNI bridge and kotlinx.serialization live in proguard-rules.pro.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":feature:chat"))
    implementation(project(":feature:library"))
    implementation(project(":engine:impl"))
    implementation(project(":engine:api"))
    implementation(project(":engine:remote"))
    implementation(project(":data:store"))
    implementation(project(":data:sources"))
    implementation(project(":core:model"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
}
