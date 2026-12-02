# 00 — Architecture

**Status:** draft for review · **Depends on:** [PRJ-DEFINITION.md](./PRJ-DEFINITION.md)

This document defines the module structure, layering, the Kotlin↔JNI boundary, and the runtime
lifecycle. It is normative for implementation. Related docs:
[01 GGUF parser](./01-gguf-parser.md) · [02 Router](./02-router.md) ·
[03 Sources & Store](./03-sources-and-store.md) · [04 Engine API](./04-engine-api.md) ·
[05 Native Build](./05-native-build.md) · [06 UX Flows](./06-ux-flows.md).

---

## 1. System layers

Top to bottom; each layer may depend only on the layers below it.

```
UI (Compose)            browser · library · chat
  │
Domain / Use-cases      "import file", "download model", "start chat", "route model"
  │
┌───────────────────────┴──────────────────────────┐
│ Source layer            Engine layer             │
│ HF · ModelScope · Local Router + InferenceEngine │
└───────────────────────┬──────────────────────────┘
  │
Data                    Model store (Room) · downloader · GGUF parser (pure Kotlin)
  │
Native                  llama.cpp + libmtmd (single fork build), via JNI
```

- The **Source layer** produces a validated `LocalModel` (via the parser) into the store.
- The **Router** consumes a `LocalModel` and produces an `EnginePlan` (see
  [02-router.md](./02-router.md)).
- The **Engine layer** executes the plan behind a single `InferenceEngine` interface
  ([04-engine-api.md](./04-engine-api.md)).

---

## 2. Gradle module layout

| Module | Type | Responsibility | Key deps |
|---|---|---|---|
| `:app` | Android app | Navigation, DI wiring, foreground services | features |
| `:core:model` | Kotlin/JVM | Domain types: `LocalModel`, `GgufInfo`, `EnginePlan`, `MessageRole`/`Conversation`, prompts, errors | — |
| `:core:gguf` | **Kotlin/JVM (no Android)** | GGUF header/metadata/tensor-table parser | `:core:model` |
| `:data:store` | Android lib | Room entities/DAOs, model library, pairing, chat history | `:core:model` |
| `:data:sources` | Android lib | `HuggingFaceSource`, `ModelScopeSource`, `LocalFileSource`, downloader | `:core:model`, `:core:gguf`, `:data:store` |
| `:engine:api` | Kotlin/JVM | `InferenceEngine`, `Session`, `SamplingParams`, `EngineError` | `:core:model` |
| `:engine:impl` | Android lib | JNI bindings to the native build; `TextEngine`, `VisionEngine` | `:engine:api` |
| `:feature:browser` | Android lib | Future dedicated remote model detail/browse flows | sources |
| `:feature:library` | Android lib | Model Repository (remote search + local library), import, storage management | sources, store |
| `:feature:chat` | Android lib | Chat, history, image and document attach, personas, params | domain |

Rules:

- **`:core:gguf` must not depend on Android.** The parser is pure JVM so it can be unit-tested with
  real GGUF fixtures on the JVM — it is the highest-leverage component to test early.
- **Native code is reachable only through `:engine:impl`.** No other module declares JNI symbols.
- `:core:model` is dependency-free (pure data), so both the parser and the UI share it.

---

## 3. Kotlin ↔ JNI boundary

Design rules that keep the boundary thin and stable:

- **File access by descriptor.** For content-URI models, pass the `ParcelFileDescriptor`'s int fd
  into JNI; the native side uses it directly. For app-private files, pass the absolute path. The
  native layer never calls back into `ContentResolver`. A descriptor covers a single-file LM only,
  and the projector stays path-based because `mtmd` has no descriptor entry point — a content-URI
  `mmproj` is not readable by the app's uid.
- **Images as decoded pixels.** Decode in Kotlin (`BitmapFactory`/`ImageDecoder`) and pass RGBA/RGB
  bytes plus `width`/`height` in a direct `ByteBuffer`. No native image decoding (matches the
  `llamacpp-jni` pattern).
- **Streaming by callback.** Native token callbacks push into a Kotlin `Flow<GenerateEvent>`; a
  `cancel()` flips an atomic flag the decode loop polls. There is exactly **one active inference call
  per loaded model**; the engine serializes calls on a dedicated thread.
- **Everything numeric crosses as primitives/arrays**, not objects; no reflection.
- **All native entry points return a status code + structured error**, never throw across JNI. Errors
  map to `EngineError` ([04-engine-api.md](./04-engine-api.md)).

---

## 4. Threading & lifecycle

- **Inference** runs on one dedicated `singleThreadContext` per loaded model (CPU decode is
  thread-hungry; oversubscription hurts). Token delivery marshals to the UI via `Flow`.
- **Downloads** are backed by a **foreground service** (long-running, survivable, resumable) — see
  [03-sources-and-store.md](./03-sources-and-store.md).
- **Loading** is heavyweight (mmap + KV alloc). It runs off the main thread with a progress state and
  is cancellable.
- **Memory pressure** (`onTrimMemory`/`ComponentCallbacks2`): unload the **projector first** (reclaims
  the vision encoder), then trim KV cache, then unload the LM as a last resort. Projector unload must
  not unload the LM.
- **Process death**: a model can always be re-loaded from the store; no inference state is persisted.

## 5. Native build strategy

**One** native build, from the PrismML fork (a superset of mainline llama.cpp). Rationale and
packaging detail: [05-native-build.md](./05-native-build.md). Consequences:

- The engine layer has exactly two implementations — `TextEngine` and `VisionEngine` — both backed by
  the same library set; `VisionEngine` additionally drives `libmtmd`.
- Quantization format (`Q2_0` / `PQ2_0` / `PTQ1_0`) is a **build capability**, not a runtime route.

---

## 6. Decisions log

| # | Decision | Rationale |
|---|---|---|
| D1 | Single native build from the PrismML fork | Fork tracks mainline and is a superset; two libs collide on `llama_*`/`ggml_*` symbols |
| D2 | Router handles **vision/text + capability gate** only | Prism is a build-time choice (D1) |
| D3 | v1 projector allowlist = `qwen3vl_merger`, `qwen2vl_merger`, `gemma3` | `qwen3vl_merger` is device-verified (spike §11.5 C1–C3); the other two give distinct, testable families; avoids mtmd churn |
| D4 | `:core:gguf` is pure Kotlin/JVM | Testable early; parser is the routing foundation |
| D5 | Images decoded in Kotlin | Matches proven Android wrappers; keeps native scope small |
| D6 | Downloads via foreground service | Resumable, survivable, verified |
| D7 | Defer the Gradle 9 / AGP 9 migration | Gradle 8.13 + AGP 8.9.2 emit two `is-` boolean-property deprecations from **AGP internals** (`BuildType.isCrunchPngs`, `BuildType.isUseProguard`) and an SDK-XML-v4 notice; none originate in our scripts. AGP 9 removes all three — revisit at the Gradle 9 bump, not before |

---

## 7. Non-goals (v1)

- Training / fine-tuning / LoRA adapters.
- Tool/function calling and structured output.
- Embeddings / re-ranking.
- Multi-user server mode; the app is a single-user on-device client.
- Audio input (audio-only projectors must be *detected and refused*, not run).

## 8. Open questions

- Target ABI set (`arm64-v8a` only vs. also `armeabi-v7a`).
- Minimum device RAM/GPU envelope to advertise support for vision.
- Whether to expose raw sampler controls or a curated preset set in v1.
