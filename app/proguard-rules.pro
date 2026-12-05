# R8 rules for the release build (docs/00-architecture.md §3, docs/04-engine-api.md §7).
#
# The app ships arm64-v8a only with no distribution key yet (see the release signingConfig in
# build.gradle.kts), so `:app:assembleRelease` is the "stripped down" artifact: R8 shrinks and
# obfuscates the Kotlin/Java code and resource shrinking drops unused resources. Native debug
# symbols are already stripped by the pinned-NDK `stripReleaseDebugSymbols` task.

# --- JNI bridge -----------------------------------------------------------------------------
# droidllm_jni.cpp binds to Java_com_droidllm_engine_impl_NativeBridge_* by the exact class and
# method names, so R8 must not rename them. The default rules keep classes with native methods,
# but being explicit also survives `-allowaccessmodification` and future refactors.
-keep class com.droidllm.engine.impl.NativeBridge { *; }

# The native decode loop resolves `onToken([BI)Z` on the runtime class of the sink it is handed
# (NativeBridge.kt), so the interface and the implementing method name must be preserved.
-keep interface com.droidllm.engine.impl.TokenSink { *; }
-keepclassmembers class * implements com.droidllm.engine.impl.TokenSink {
    public boolean onToken(byte[], int);
}

# --- kotlinx.serialization ------------------------------------------------------------------
# The compiler plugin generates the serializers, but the companion `serializer()` lookups and the
# `SerialDescriptor` reflection paths still need these keeps (DTOs live in :engine:remote and
# :data:sources). @SerialName values are baked into the generated descriptor, so the field names
# themselves are safe to obfuscate.
-if @kotlinx.serialization.Serializable class **
-keepclassmembers class <1> {
    static <1>$Companion Companion;
}
-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}
-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}
-if @kotlinx.serialization.Serializable class ** {
    public static ** INSTANCE;
}
-keepclassmembers class <1> {
    public static <1> INSTANCE;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class **$$serializer { *; }

# --- Diagnostics ----------------------------------------------------------------------------
# Keep usable line numbers in release crash reports without shipping a full debug build.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# OkHttp references optional platform classes it ships without.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
