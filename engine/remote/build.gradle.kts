plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

// The remote runtime (docs/09-remote-providers.md §5): a second InferenceEngine that streams an
// OpenAI-compatible server's SSE into the same Flow<GenerateEvent> the local engine produces. It has
// no native build, so unlike :engine:impl it is a plain Android library.
android {
    namespace = "com.droidllm.engine.remote"
    compileSdk = 35

    defaultConfig {
        minSdk = 35
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        // The image path builds an android.graphics.Bitmap, which the JVM test needs shadowed.
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // `InferenceEngine` / `Session` / `Prompt` / `GenerateEvent` are this module's API surface.
    api(project(":engine:api"))
    // `RemoteProvider` / `MessageRole` come from here and are part of the public API.
    api(project(":core:model"))

    // Constructed with a caller-owned OkHttpClient, so OkHttp is part of the public API (callers own
    // timeouts and interceptors, like :data:sources).
    api(libs.okhttp)
    // Only used to read and decode the SSE chunks; no signature exposes it.
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    // The SSE stream is exercised against a real local HTTP server rather than a mocked client.
    testImplementation(libs.okhttp.mockwebserver)
}
