plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.droidllm.feature.chat"
    compileSdk = 35

    defaultConfig {
        minSdk = 35
    }

    buildFeatures {
        compose = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // LocalModel / EnginePlan / RouteRequest are part of this module's UI-facing surface.
    api(project(":core:model"))
    // Session / InferenceEngine / Prompt / SamplingParams drive the chat.
    api(project(":engine:api"))
    // RemoteChatBackend opens a RemoteSession through the RemoteEngine (docs/09-remote-providers.md §2).
    implementation(project(":engine:remote"))
    // The chat ViewModel's constructor takes the library and the header reader, so they are API.
    api(project(":data:store"))
    api(project(":data:sources"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)

    testImplementation(libs.junit)
}
