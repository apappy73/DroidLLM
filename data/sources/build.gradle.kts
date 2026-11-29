plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "com.droidllm.data.sources"
    compileSdk = 35

    defaultConfig {
        minSdk = 35
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // GgufInfo / LocalModel are part of this module's public API.
    api(project(":core:model"))
    // LocalFileSource persists through LocalModelRepository, so :data:store is part of the API too.
    api(project(":data:store"))
    // The parser is injectable (GgufReader / SeekableSource), so it is part of the API.
    api(project(":core:gguf"))

    // LocalFileSource.parse/import are suspend functions and hop to Dispatchers.IO.
    implementation(libs.kotlinx.coroutines.core)

    // HuggingFaceSource is constructed with an OkHttpClient / HttpUrl, so OkHttp is part of this
    // module's public API (callers own timeouts, caching and interceptors).
    api(libs.okhttp)
    // Only used to decode source responses; no signature exposes it.
    implementation(libs.kotlinx.serialization.json)

    testImplementation(libs.junit)
    // Tests build an in-memory DroidLlmDatabase; Room is `implementation` in :data:store, so it is
    // not on this module's classpath transitively.
    testImplementation(libs.room.runtime)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    // Remote sources are tested against a real local HTTP server rather than a mocked client.
    testImplementation(libs.okhttp.mockwebserver)
}
