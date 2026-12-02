# 04 — Inference Engine API

**Status:** draft for review · **Module:** `:engine:api` (+ `:engine:impl`)

> **Implemented** as `:engine:api` (pure Kotlin/JVM): `InferenceEngine`, `Session`, `LoadedModel`,
> `Prompt`/`ChatTurn`/`ImageInput`, `GenerateEvent`/`StopReason`, `LoadParams`/`SamplingParams` and
> `EngineError`. `:engine:impl` provides the JNI to the PrismML fork: **`TextEngine`** (text
> runtime) and **`VisionEngine`** (`libmtmd` multimodal) are both implemented.

One interface for both engines. The router produces an `EnginePlan`; the engine layer executes it. The
UI never sees `TextEngine` vs `VisionEngine` — only the uniform API below.

---

## 1. Interface

```kotlin
interface InferenceEngine {
    /** Load a plan. Heavyweight; off-main-thread, cancellable, progress-reporting. */
    suspend fun load(plan: EnginePlan, params: LoadParams): LoadedModel

    /** Stream tokens. Cancellation via the calling coroutine's scope. */
    fun generate(session: Session, input: Prompt, params: SamplingParams): Flow<GenerateEvent>

    /** Free the projector only (vision), reclaiming the vision encoder's memory. */
    suspend fun unloadProjector(session: Session)

    suspend fun unload(session: Session)
}

// The whole conversation is resent every turn, but the engine reuses its KV cache across turns
// (see §1.1); reuse is an optimisation, so the caller still sends the full transcript.
data class Prompt(val turns: List<ChatTurn>, val system: String? = null)

data class ChatTurn(
    val role: MessageRole,                    // shared with the store and the UI, :core:model
    val text: String,
    val images: List<ImageInput> = emptyList() // only the last turn may carry images
)

data class ImageInput(val rgba: ByteArray, val width: Int, val height: Int)

sealed interface GenerateEvent {
    data class Token(val text: String, val tokenId: Int) : GenerateEvent
    data class Stats(val promptTokens: Int, val generatedTokens: Int, val tokensPerSec: Double) : GenerateEvent
    data class Finished(val reason: StopReason) : GenerateEvent
    data class Failed(val error: EngineError) : GenerateEvent
}
```

### 1.1 Multi-turn contract

`MessageRole` is the single role type shared by the store, the UI and the engine; it lives in
`:core:model` (the bottom of the dependency graph) so no layer introduces its own enum. The engine's
API adds `MessageRole.wireName()` (`"user"` / `"assistant"`), the spelling llama.cpp's chat templates
expect.

The caller still resends the *entire* conversation every turn — `Prompt.turns` is oldest-first and
always ends with the turn to answer — and native renders all of it through the model's chat template
before decoding. The engine is **no longer stateless**, though: it keeps the KV cache between turns and
reuses it (`docs/08-improvement-plan.md` §2 A1). Each `generate` renders the conversation to token
ids, finds the longest common prefix with the ids it evaluated last time, trims the cache to that
prefix (`llama_memory_seq_rm`) and decodes only the remainder, so time-to-first-token stops growing
with chat length. When the window fills it rolls the cache forward (`llama_memory_seq_add`) instead of
failing the turn.

Reuse is a pure optimisation and never part of the contract: the caller must still resend the full
transcript, and an edited or re-rendered earlier turn simply shortens the shared prefix. A turn that
carries images **disables reuse** and clears the cache (mtmd expands each image into a variable number
of tokens, so its positions cannot be reconciled with the text path); the next text turn then prefills
in full. Reuse can also be switched off at runtime — `adb shell setprop debug.droidllm.kv_reuse 0` —
to get the pre-A1 stateless prefill.

Across JNI the turns are passed as two parallel arrays:

```
generate(handle, system, roles: Array<String>, contents: Array<String>, chatTemplate, params, sink)
```

Native (`droidllm_jni.cpp`) zips `roles[i]`/`contents[i]` into chat messages, prepends the system
message when non-null, and formats them with `llama_chat_apply_template` (plan-supplied template →
`llama_model_chat_template` → built-in default → a plain `role: content` transcript fallback). A
turn's images are folded into the content of that turn; the multimodal entry point ingests them as
mtmd chunks. The arrays must have equal length; the engine builds them from `Prompt.turns`.

## 2. Implementations

| Impl | Backing | Notes |
|---|---|---|
| `TextEngine` | llama.cpp (fork build) | standard text decode |
| `VisionEngine` | llama.cpp + `libmtmd` | loads LM + projector; tokenizes image chunks |

Both share the same context/sampler plumbing; `VisionEngine` additionally creates an mtmd context from
the projector and converts images into mtmd input chunks. **Images are decoded in Kotlin** and passed
as RGBA bytes — no native image decoding.

> The `libmtmd` public API is experimental ([05-native-build.md](./05-native-build.md)). Keep every
> mtmd call inside `:engine:impl` so an API change is a one-module fix.

## 3. Load params & sampling params

```kotlin
data class LoadParams(
    val contextLength: Int,           // default from model, capped by device
    val nThreads: Int? = null,        // default: performance-ish cores
    val nGpuLayers: Int? = null,      // -1 = all layers; see backend notes
    val offloadProjector: Boolean = true,
    val imageMaxTokens: Int? = null,   // vision only; default if null (mtmd fixes it at init)
    val kvTypeK: KvCacheType? = null,  // KV-cache key type; null = F16 default (D5)
    val kvTypeV: KvCacheType? = null   // KV-cache value type; null = F16 default (D5)
)

data class SamplingParams(
    val temperature: Float = 0.7f,
    val topK: Int = 40, val topP: Float = 0.95f, val minP: Float = 0f,
    val repeatPenalty: Float = 1.0f, val repeatLastN: Int = 64,
    val presencePenalty: Float = 0f,
    val seed: Long? = null,
    val stop: List<String> = emptyList(),
    val enableThinking: Boolean? = null // mapped to chat_template_kwargs where supported
)
```

Notes:
- **Chat templating**: format prompts with the model's `tokenizer.chat_template` (Jinja). Without it,
  prompts are wrong for most instruct models. Use a Jinja engine, or the equivalent built into
  llama.cpp's chat-template handling. Bonsai/Bonsai-2 models additionally require sampler settings
  that have **no GGUF metadata key** (e.g. presence penalty) — expose them (see the Bonsai model
  cards).
- **`imageMaxTokens`** (a **load** param, not sampling): vision tokens eat context and mtmd fixes the
  budget at projector init, so it is passed on `load`; default it so small-context models don't
  truncate text, and surface it in the chat UI (see [06-ux-flows.md](./06-ux-flows.md)). Changing it
  requires a reload.
- **KV-cache quant** (`kvTypeK` / `kvTypeV`, `KvCacheType { F16, Q8_0, PQ2_0M }`): stores the cache at
  a narrower type so a longer context fits the same memory (`docs/08-improvement-plan.md` §5.3 D5).
  `null`/`F16` leaves the engine default untouched; a quantized V cache needs flash attention, which
  the JNI auto-enables. It is a **load** param, so changing it reloads the model.
- **Presets**: ship per-family sampler presets (e.g. Bonsai's recommended values) so users get correct
  defaults without reading model cards.
- **Runtime knobs**: the load params the UI exposes — `contextLength`, `nThreads`, `nGpuLayers`
  (acceleration) and `kvTypeK` / `kvTypeV` (KV-cache preset) — come from the persisted runtime settings
  (`docs/03-sources-and-store.md` §7) and are read at `load` time, so changing them reloads the model
  (`docs/06-ux-flows.md` §4). A requested `contextLength` is clamped **down** to the router's
  `fittingContextLength`, so asking for more than the device can hold is harmless and never fails the
  load.

## 4. Streaming & cancellation

- `generate` returns a cold `Flow`; collection drives the decode loop on the engine's dedicated thread.
- Cancelling the collection (or `session.cancel()`) flips an atomic flag the loop polls; the flow
  completes with `Finished(StopReason.CANCELLED)`.
- Stats events are emitted at least at finish; optionally periodically for a live tok/s readout.

## 5. Memory estimator

Exposed **before download and before load** (drives `E_INSUFFICIENT_MEMORY` and the model-detail
"estimated RAM" display).

```
estimateBytes = lmBytes
              + kvCacheBytes
              + (vision ? projectorBytes + visionActivationBytes : 0)
              + runtimeOverhead

kvCacheBytes ≈ contextLength × kvBytesPerToken
kvBytesPerToken ≈ 2 (K and V) × nLayers × nKvHeads × headDim × bytesPerElem   // fp16 = 2, quantized < 2
```

- `lmBytes` ≈ sum of file sizes (mmap means it is not all resident at once, but budget as if it is).
- `runtimeOverhead` ≈ 10–20% for allocator/backend scratch.
- The constants must be **calibrated on real devices** during the Phase 0 spike; keep them in one
  place so calibration is a data change.

## 6. Error model

```kotlin
sealed interface EngineError {
    data object ModelNotFound : EngineError
    data object LoadFailed_Model : EngineError          // corrupt / unsupported arch
    data object LoadFailed_Projector : EngineError      // → E_LOAD_FAILED_PROJECTOR (see router)
    data object OutOfMemory : EngineError
    data object ContextOverflow : EngineError           // prompt+image exceeds context
    data object UnsupportedQuantization : EngineError
    data class Unknown(val message: String) : EngineError
}
```

Engine errors map 1:1 to the router's failure catalog ([02-router.md §5](./02-router.md)) before they
reach the UI, so the user always sees actionable copy.

## 7. Threading contract

- Exactly one `Session` per loaded model; calls are serialized by the engine (single decode thread).
- Token delivery marshals to the caller's dispatcher; UI collects on the main dispatcher.
- `load` / `unload` / `generate` are mutually exclusive per session.

## 8. Open items (verify against the pinned commit)

- Exact mtmd calls: create context from projector, add image bitmap, tokenize to chunks, eval chunks.
- Context-shift / KV-cache reuse across turns — **done** (`docs/08-improvement-plan.md` §2 A1): reuse
  uses `llama_memory_seq_rm` / `llama_memory_seq_add` and image turns opt out with a full clear (§1.1).
- GPU offload knobs and the projector-offload flag (`--no-mmproj-offload` equivalent).
