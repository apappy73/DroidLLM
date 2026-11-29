plugins {
    `java-library`
    alias(libs.plugins.kotlin.jvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    // `EnginePlan` is part of this module's public API: `load` takes it, `LoadedModel` returns it.
    api(project(":core:model"))
    // `generate` returns a `Flow<GenerateEvent>`, so coroutines are part of the public API too.
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
}
