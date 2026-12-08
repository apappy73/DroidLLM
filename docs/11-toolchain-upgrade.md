# 11 — Toolchain Upgrade (AGP 9 · Kotlin 2.5 · Gradle 9.9)

**Status:** assessment for review · **Related:** [05-native-build.md](./05-native-build.md) (NDK/engine
pin), [03-sources-and-store.md](./03-sources-and-store.md) (Room/store), [08-improvement-plan.md](./08-improvement-plan.md)
· **Part of:** [PRJ-DEFINITION.md](./PRJ-DEFINITION.md)

Assesses moving the build off the current **AGP 8.9.2 / Gradle 8.13 / Kotlin 2.2.0** base to **AGP 9.x
with built-in Kotlin**, so the project stays current without a per-model patch treadmill.

> **This is a pure-Android project (no KMP).** None of the KMP migration paths (the
> `com.android.kotlin.multiplatform.library` plugin swap, the Android app/library module split, the
> `androidMain`/`androidHostTest` source-set renames) apply. Only the **"Built-in Kotlin"** and
> **"Pure Android Tips"** parts of the AGP 9 migration apply.

---

## 1. Current baseline

| Component | Version |
|---|---|
| Gradle wrapper | 8.13 |
| AGP | 8.9.2 |
| Kotlin (KGP) | 2.2.0 |
| KSP | 2.2.0-2.0.2 |
| Room | 2.7.2 (`androidx.room:*`) |
| JDK / toolchain | 17 (`jvmToolchain(17)`, `JavaVersion.VERSION_17`) |
| compileSdk / minSdk / targetSdk | 35 / 35 / 35 |
| NDK | 28.2.13676358 (r28c) |
| Compose | Jetpack Compose 1.7.6 (`org.jetbrains.kotlin.plugin.compose`) |

## 2. Target baseline (latest stable, Dec 2026)

| Component | Latest stable | AGP 9 skill floor | Note |
|---|---|---|---|
| Gradle | **9.9.3** | 9.1.0+ | far above the floor — confirm AGP 9.0's upper bound |
| AGP | **9.0.1+** | 9.0.0 (9.0.1+ rec.) | skill target; confirm the latest AGP 9.x |
| Kotlin (KGP) | **2.5.0** | 2.3.0+ rec. | AGP 9 auto-raises KGP to ≥2.2.10; 2.5.0 stays |
| KSP | (Kotlin-aligned) | 2.3.1 (2.3.6 rec.) | no longer tied to KGP since 2.3.0; must support Kotlin 2.5.0 |
| Room | **3.0.3** (`androidx.room3:*`) | — | **major artifact-group change** — see §3 |
| JDK | **Java SE 27** | 17+ | very new; keep the daemon on 17/21 — see §3 |
| SDK Build Tools | **36.0.0** | 36.0.0 | AGP 9 requirement; likely `compileSdk 35 → 36` |
| NDK | **r30 (30.0.16248370)** | 28.2.13676358 (r28c default) | **orthogonal to AGP 9** — see §3 |

## 3. Impact recheck (per the supplied versions)

Applying the latest-stable list changes three things versus a plain AGP-9 bump:

- **Room 3.0.3 is not a version bump — it is an artifact-group change.** Room 3 moves from
  `androidx.room:*` to **`androidx.room3:*`** (`androidx.room3:room3-runtime`, `room3-ktx`,
  `room3-compiler` via KSP). This touches `:data:store` (runtime + ktx + compiler) and `:data:sources`
  (`testImplementation` room-runtime), and Room 3 may carry **API/schema changes** on top of the
  coordinate move. Treat this as its own workstream with its own test pass — not as part of the
  toolchain bump.
- **NDK r30 is orthogonal to AGP 9.** AGP 9's *default* NDK is r28c, which is exactly what the project
  already pins; the pinned engine build (`docs/05-native-build.md`) is validated on r28c. Bumping to r30
  is a **native-build change** (llama.cpp/CMake toolchain, 16 KB alignment, `stripReleaseDebugSymbols`)
  and must be validated separately. Recommendation: keep r28c for the AGP-9 move; evaluate r30 as an
  independent item.
- **Kotlin 2.5.0 / Gradle 9.9.3 / Java 27 are all "above floor".** Higher-than-minimum is generally
  fine, but the risk moves to **upper-bound compatibility**: does AGP 9.0.x validate KGP 2.5.0, and is
  Gradle 9.9.3 inside AGP 9.0's supported range? Also, running the Gradle daemon on **JDK 27** is well
  ahead of AGP 9's JDK-17 floor and is untested — keep the toolchain/`compileOptions` at 17 and prefer an
  **LTS (21)** for the daemon unless 27 is specifically required.

Everything else from the earlier assessment is unchanged, and the wins in §5 still hold.

## 4. Module inventory

| Module | Kind | Plugins | Migration touch |
|---|---|---|---|
| `:app` | Android app | `android.application`, `kotlin.android`, `kotlin.compose` | drop `kotlin.android`; NDK pin, R8/minify, `buildConfigField` |
| `:core:model` | JVM lib | `kotlin.jvm` | unaffected by AGP (KGP/Gradle only) |
| `:core:gguf` | JVM lib | `java-library`, `kotlin.jvm` | unaffected by AGP |
| `:engine:api` | JVM lib | `java-library`, `kotlin.jvm` | unaffected by AGP |
| `:data:store` | Android lib | `android.library`, `kotlin.android`, **`ksp`** | drop `kotlin.android`; **Room 3** + KSP |
| `:data:sources` | Android lib | `android.library`, `kotlin.android`, `kotlin.serialization` | drop `kotlin.android`; Room 3 test dep |
| `:engine:impl` | Android lib | `android.library`, `kotlin.android` | drop `kotlin.android`; **CMake/NDK stays on `com.android.library`** |
| `:engine:remote` | Android lib | `android.library`, `kotlin.android`, `kotlin.serialization` | drop `kotlin.android` |
| `:feature:chat` | Android lib | `android.library`, `kotlin.android`, `kotlin.compose` | drop `kotlin.android` |
| `:feature:library` | Android lib | `android.library`, `kotlin.android`, `kotlin.compose` | drop `kotlin.android` |

## 5. Why this is a low-risk case

Verified against the skill's known-issues list — the following **do not apply** here:

- **No KMP** → plugin swap, module split, and source-set renames are irrelevant.
- **No `buildSrc`/`build-logic`** → convention-plugin / `BaseExtension` rewrites don't apply (grep: clean).
- **No variant APIs** (`applicationVariants`/`libraryVariants`/`variantFilter`) → removed-API breakage avoided.
- **NDK/CMake stays on `com.android.library`** → the KMP-plugin "NDK/JNI unsupported" split does not apply. *Key win.*
- **Unique namespaces** across modules → `android.uniquePackageNames=true` default satisfied.
- **`targetSdk` already explicit (35)** → `targetSdk`-defaults-to-`compileSdk` change satisfied.
- **No kapt** (Room uses KSP) → kapt-incompatibility avoided.
- **No Java `switch` on R** → R-non-final change is a non-issue.
- **No detekt/ktlint/Hilt/Apollo/protobuf/Paparazzi/SQLDelight/safe-args** → plugin-compat table is empty.
- App already uses `proguard-android-optimize.txt` and has **no consumer ProGuard rules**.

## 6. Required changes

**Versions**
1. Gradle wrapper `8.13` → `9.9.3` (or the version AGP declares supported).
2. AGP `8.9.2` → `9.0.1+`.
3. Kotlin `2.2.0` → `2.5.0`; pin compose/serialization plugins to the same KGP.
4. KSP → the release supporting Kotlin 2.5.0 + AGP 9 (§2 floor: ≥2.3.1).
5. SDK Build Tools `36.0.0`; `compileSdk 35 → 36` (max API 36.1).

**Plugins / DSL**
6. **Remove `org.jetbrains.kotlin.android`** from the root `build.gradle.kts` and all eight Android
   modules, and delete the `kotlin-android` alias from `gradle/libs.versions.toml`. Built-in Kotlin
   replaces it.
7. **Keep** `kotlin.compose` and `kotlin.serialization`.
8. **Verify** the `kotlin { jvmToolchain(17) }` blocks in the Android modules under built-in Kotlin —
   may need to become `kotlin { compilerOptions { jvmTarget = JVM_17 } }` or be dropped (jvmTarget
   defaults to `compileOptions.targetCompatibility`, already 17). JVM-only modules keep `kotlin.jvm`.

**Room 3 (separate workstream)**
9. Switch `:data:store` and `:data:sources` to `androidx.room3:*`; re-run store tests and confirm the
   generated schema / DAO APIs are unchanged or migrated.

**Properties / R8 / environment**
10. `gradle.properties` — nothing to remove (no legacy/removed properties present); review new defaults.
11. Re-verify `:app` release with `android.r8.strictFullModeForKeepRules=true` (rules look explicit).
12. IDE must be **Android Studio Otter 3 (2025.2.3)+**; IntelliJ IDEA will not sync AGP 9.

## 7. Risk register

| Risk | Severity | Notes |
|---|---|---|
| Room 3 artifact-group + API change | **High** | coordinate + API migration, separate from the toolchain bump |
| Upper-bound compat: KGP 2.5.0 / Gradle 9.9.3 vs AGP 9.0.x | Med | confirm AGP 9.x validates these |
| JDK 27 as the Gradle daemon | Med | AGP 9 floor is 17; prefer LTS 21 for the daemon |
| NDK r28c → r30 | Med | orthogonal native-build risk; validate separately |
| Build Tools 36 / compileSdk 36 pull | Low-Med | mechanical, all Android modules |
| Kotlin 2.2 → 2.5 deprecation surface | Low-Med | may surface new warnings/errors |
| `jvmToolchain` under built-in Kotlin | **Unknown** | validate on a real build |
| Native release build under `--rerun-tasks` (CMake + 3 patches) | Low | verify patches still apply/compile |

## 8. Recommended phasing

Keep every step revertible; do not flip all axes at once.

- **Stage 0 — Room 3 (independent).** Move `:data:store`/`:data:sources` to `androidx.room3:*` on the
  **current** toolchain, build, and run the store tests. Isolates the highest-risk change.
- **Stage 1 — Kotlin/KSP (on current AGP 8.9.2 / Gradle 8.13).** Bump Kotlin → 2.5.0 and KSP to the
  aligned release, build, and test. Isolates Kotlin-2.5 fallout from AGP-9 fallout.
- **Stage 2 — Gradle + AGP 9 + built-in Kotlin.** Gradle 9.9.3 → AGP 9.0.1 → drop `kotlin-android` →
  Build Tools/compileSdk 36. Full build + release (`--rerun-tasks`) + tests.
- **Later — optional axes.** NDK r30 and a JDK-27 daemon are evaluated on their own, validation-gated.

## 9. Verification checklist

- [ ] `./gradlew build` succeeds
- [ ] `:app:assembleRelease --rerun-tasks` succeeds (CMake + all three port patches apply & compile)
- [ ] `:app:testReleaseUnitTest` / module unit tests pass (`:core:*`, `:data:*`, `:engine:*`)
- [ ] Room store tests pass on `androidx.room3:*`
- [ ] `:engine:impl` device tests still build
- [ ] No `org.jetbrains.kotlin.android` in any build file or the catalog
- [ ] No `com.android.library`/`com.android.application` used with KMP (N/A — not a KMP project)
- [ ] No removed properties in `gradle.properties`
- [ ] `targetSdk` explicit in `:app`
- [ ] No deprecation warnings about variant API or DSL

## 10. Open questions

1. What is the **latest AGP 9.x** release (the skill targets 9.0.1)? Confirm it validates KGP 2.5.0 and
   Gradle 9.9.3.
2. Which **KSP** release supports **Kotlin 2.5.0** + AGP 9?
3. Is adopting **Room 3** in scope for this upgrade, or deferred?
4. Is **NDK r30** in scope, or kept at r28c (the AGP 9 default and the engine's validated toolchain)?
5. Which **JDK** should run the Gradle daemon — 17, LTS 21, or 27?
