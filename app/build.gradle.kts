plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.droidllm.app"
    compileSdk = 35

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
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":feature:chat"))
    implementation(project(":engine:impl"))
    implementation(project(":engine:api"))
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
