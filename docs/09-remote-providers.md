# 09 — Remote Providers (External Models)

**Status:** draft — review questions resolved (R1–R12) · **Related:** [00-architecture.md](./00-architecture.md) (layers, DI),
[04-engine-api.md](./04-engine-api.md) (the engine contract this reuses), [03-sources-and-store.md](./03-sources-and-store.md)
(Room + sources), [06-ux-flows.md](./06-ux-flows.md) (chat, settings, repository) ·
**Part of:** [PRJ-DEFINITION.md](./PRJ-DEFINITION.md)

> **Premise.** DroidLLM runs models *on the device* through the PrismML llama.cpp fork. This document
> specifies an **opt-in second backend** that lets the same chat talk to **external** models over the
> network — OpenAI, a self-hosted **LiteLLM** gateway, Ollama, LM Studio, llama.cpp `server`, vLLM,
> OpenRouter, and anything else that speaks the **OpenAI Chat Completions** dialect. The local path
> ([04-engine-api.md](./04-engine-api.md)) is not touched: the UI already consumes only
> `Flow<GenerateEvent>`, so a remote backend is another producer of that stream.

---

## 0. Why this doc exists

Today the app is *offline-first*: every model is a GGUF in the store, routed by
[ModelRouter.kt](../core/model/src/main/kotlin/com/droidllm/core/model/ModelRouter.kt), loaded through a
native `InferenceEngine`, and streamed as `GenerateEvent`s that
[ChatViewModel.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatViewModel.kt) renders.

That single contract — `Flow<GenerateEvent>` in, streamed tokens out — is the whole reason a remote
backend is small: history, streaming, the reasoning collapse
([AssistantText.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/AssistantText.kt)),
edit/retry, read-aloud, and stats **already work off `GenerateEvent`** and need no change. What is
missing is only the producer: *something that turns a selected model into a stream of tokens without a
GGUF, the router, or the native loader.*

**LiteLLM is not a library we embed.** It is a Python SDK **and** an OpenAI-compatible **proxy/gateway**.
You cannot run it inside an Android app. Its value here is that its proxy is *one concrete instance of the
dialect we target* — so "support LiteLLM" and "support OpenAI/Ollama/open-weight servers" are the *same
feature*, not two.

---

## 1. Goal & non-goals

**Goal.** Let a user add one or more **providers** — picked from a **built-in preset catalog** of known
services (R12) or entered manually — then list their **models**, pick one in the chat picker next to the
local models, and chat with it with full parity for streaming, stop, reasoning, images, usage stats, and
error copy. Images are sent **pass-through with no capability detection**: the app never checks whether
the model accepts images (R8).

**Non-goals (v1 of this feature).**

- Tool / function calling, structured output, embeddings — same as the app's v1 non-goals
  ([00-architecture.md §7](./00-architecture.md)).
- Bundling or shipping any Python/LiteLLM code, or running a proxy *inside* the app.
- Direct provider-native dialects (Anthropic Messages API, Gemini `generateContent`). Reach those
  through a LiteLLM gateway first; native adapters are a possible follow-on (R4).
- **Vision capability detection / probes** (R8) — no modality flag, no heuristic, no probe. An image is
  sent as-is; a model that cannot use it returns an error the app surfaces (§3.2).
- Uploading local documents/PDFs to remote models in a way that silently leaves the device. PDF OCR
  stays local-only (§7).
- Multi-user or shared keys.

---

## 2. The one seam: `ChatTarget` → `ChatBackend`

The chat layer today holds `loadedModel: LoadedModel?` + `activeEngine: InferenceEngine?` and, in
`loadInternal` / `stream`, does router→load→generate. That orchestration is the seam. We formalise it
into a **backend**, chosen by the **target**:

```kotlin
// :core:model — the picker now holds either kind of model
sealed interface ChatTarget {
    val id: String          // stable key: "local:42" | "remote:3:gpt-4o"
    val displayName: String
    val isRemote: Boolean   // for the badge; not a routing branch
    data class Local(val model: LocalModel) : ChatTarget
    data class Remote(val provider: RemoteProvider, val model: RemoteModel) : ChatTarget
}

// :feature:chat — the seam the ViewModel depends on instead of EngineSet + ModelRouter directly
interface ChatBackend {
    /** Router+load for local, config validation for remote. Returns null after setting [onRefusal]. */
    suspend fun open(target: ChatTarget, params: OpenParams): OpenResult?

    /** The identical stream the UI already consumes. No new event types. */
    fun generate(session: Session, prompt: Prompt, params: SamplingParams): Flow<GenerateEvent>

    suspend fun close(session: Session)
}

data class OpenResult(
    val session: Session,
    val engine: InferenceEngine,   // local: Text/Vision engine; remote: RemoteEngine
    val capabilities: Capabilities,
    val warnings: List<String>,    // router warnings; empty for remote
)

data class Capabilities(
    val vision: Boolean,           // local: plan is vision; remote: always true — images offered, no probe (R8)
    val ocr: Boolean,              // deepseekocr; always false for remote
    val thinking: Boolean,         // session.supportsThinking, or provider's thinking support
    val contextLength: Int,        // plan context; remote: 0 = no fixed window (R9 — remote context is unlimited)
)
```

Two implementations:

- **`LocalChatBackend`** — *moves today's `loadInternal`/`route`/`EngineSet.forPlan` verbatim* behind
  `open`. Zero behaviour change to the verified native path; the router, `LoadParams`, the thermal
  thread cap, the memory gate and "Try anyway" all stay exactly as they are.
- **`RemoteChatBackend`** — validates provider config, creates a lightweight `RemoteSession` (no memory,
  no projector), and returns a `RemoteEngine` that streams OpenAI SSE.

`ChatViewModel` then reads `selectedTarget` instead of `selectedModelId`, calls
`backend.open(...)` in `loadSelected`/`loadTarget`, and `backend.generate(...)` in `stream`. Everything
downstream of `generate` — `appendToAssistant`, `Stats`→context bar, `Finished`→save+TTS,
`Failed`→`userMessage()` — is untouched.

> **Why not `EnginePlan.Remote`?** `EnginePlan` is the *router's* output over a `LocalModel` + parsed GGUF
> + device facts ([ModelRouter.kt](../core/model/src/main/kotlin/com/droidllm/core/model/ModelRouter.kt)).
> A remote model has none of those; adding a case would force fake `ModelFiles`, empty `GgufInfo`s and
> device-memory checks into a pure routing decision. The backend seam keeps the router's domain clean and
> keeps the native contract ([InferenceEngineContractTest](../engine/api/src/test/kotlin/com/droidllm/engine/api/InferenceEngineContractTest.kt))
> meaningful.

`InferenceEngine` itself is **unchanged**; `RemoteEngine` implements it so the backend can share
`generate`/`close` plumbing, but its `load(plan, …)` is never used (the remote backend constructs its
session directly). The doc flags that one method mismatch so the implementer keeps `InferenceEngine`'s
local meaning intact.

---

## 3. Wire mapping — OpenAI Chat Completions

One dialect covers the whole target list. The remote engine speaks **`POST {baseUrl}/chat/completions`
with `stream: true`**.

| App concept | Request field |
|---|---|
| `Prompt.system` | a leading `{"role":"system"}` message |
| `ChatTurn(role, text)` | `{"role":"user"\|"assistant","content": …}` |
| `ChatTurn.images` (last turn) | `content: [{"type":"text",…},{"type":"image_url","image_url":{"url":"data:image/jpeg;base64,…"}}]` — sent unconditionally, no capability gate (R8) |
| `SamplingParams.temperature/topP/stop/seed` | `temperature`/`top_p`/`stop`/`seed` |
| `SamplingParams.repeatPenalty` | `frequency_penalty` (approximate; native `repeat_penalty` has no exact twin) |
| `SamplingParams.enableThinking` | provider-specific: `reasoning_effort`, or `extra_body.chat_template_kwargs` (LiteLLM passes it through) |
| usage reporting | `stream_options: {"include_usage": true}` |
| model id | `model` |

**Response stream** (`text/event-stream`, `data:` lines, terminated by `data: [DONE]`):

| SSE | `GenerateEvent` |
|---|---|
| request sent | `Started(promptTokens = 0)` (exact prompt count only if `usage` arrives) |
| `choices[].delta.content` | `Token(text, tokenId = -1)` |
| `choices[].delta.reasoning_content` / `.reasoning` | `Token("<think>"+text)` … normalized in-band, then `"</think>"` at close (§3.1) |
| inter-chunk timing | `Progress(generatedTokens, tokensPerSec)` (throttled, like native) |
| final `usage` chunk | `Stats(promptTokens, generatedTokens, tokensPerSec)` |
| `choices[].finish_reason` | `Finished(STOP→END_OF_TEXT, length→MAX_TOKENS, content_filter→END_OF_TEXT)` or `STOP_SEQUENCE` when a `stop` string matched |
| OkHttp/HTTP error | `Failed(EngineError.Remote… )` (§3.2) |
| coroutine cancellation | OkHttp call cancelled → `Finished(CANCELLED)` |

`tokenId = -1` is honest: a remote provider does not expose token ids; nothing in the app depends on it.

### 3.1 Reasoning parity

[splitAssistantText](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/AssistantText.kt) already
separates `<think>…</think>` from the answer, so the remote engine **normalizes** a provider's separate
reasoning field into in-band tags: on the first `reasoning_content`/`reasoning` delta it emits a
`<think>` opener, and on the first content delta (or stream end) it emits `</think>`. This reuses the
native shim's approach (the native side re-injects opener tags models omit) and keeps the collapsible
reasoning UI identical across backends. Models that already emit inline ` thinking` need no special case.

### 3.2 Error taxonomy

Native errors map through `EngineError` → `userMessage()`
([ChatViewModel.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatViewModel.kt)). Remote
adds cases with plain-language copy (§7), never raw JSON:

| Condition | New `EngineError` | User copy |
|---|---|---|
| DNS/TLS/timeout | `RemoteUnreachable` | "Couldn't reach the provider. Check your connection and the server address." |
| 401 / 403 | `RemoteAuthFailed` | "The provider rejected the key. Check it and try again." |
| 429 | `RemoteRateLimited` | "The provider is rate-limiting. Wait a moment and try again." |
| 5xx / malformed body | `RemoteBadResponse` | "The provider returned an unexpected response." |
| prompt too long (400) | `RemoteContextOverflow` | "This message is too long for the provider's context window." |
| image sent to a non-vision model (400 / modality error) | `RemoteUnsupportedInput` | "This model can't use images. Try a vision-capable model." |

A **transient status** (a 5xx, or a 408/425) is a gateway blip rather than a verdict, so before
reporting it the engine re-sends the request **once**. The retry happens before any event is emitted, so
it is invisible and cannot duplicate output; a 429 is deliberately not retried — a rate limit needs a
wait, and its copy already says so.

---

## 4. Data model & persistence

New, **additive** Room tables in `:data:store` (schema bump per the project's additive rule —
[08-improvement-plan.md §1](./08-improvement-plan.md)).

```
remote_providers(
  id, displayName, baseUrl, kind, apiKey, createdAt, updatedAt
)
remote_models(
  providerId (FK), modelId, displayName, supportsThinking,
  contextLength, lastSeenAt
)
```

- `kind` ∈ `OPENAI_COMPATIBLE` (v1 only; the enum leaves room for native dialects later).
- `baseUrl` is the OpenAI base, e.g. `https://api.openai.com/v1`, `http://box:4000/v1`.
- The model list is a **cache** filled from `GET {baseUrl}/models` (supported by OpenAI, LiteLLM,
  Ollama, LM Studio, vLLM, OpenRouter). Fetch on provider save/refresh; fall back to a manually typed
  model id when a server does not implement `/models`.
- `contextLength` in the cache stays `null`; a remote target declares **no window** (decision R9 —
  remote context is unlimited), so the app never budgets or shrinks it and the inspector shows a plain
  usage figure instead of a bar. Over-long prompts are the provider's to report (§3.2).
- **Keys — migrate now (decision R7).** Provider keys **and** the existing `app_settings.hfToken`
  ([AppSettingsEntity.kt](../data/store/src/main/kotlin/com/droidllm/data/store/AppSettingsEntity.kt))
  move to Keystore-backed encrypted storage in this work, so the field is ready for any future
  credential (more keys, service accounts, OAuth tokens) without a second migration. Room keeps a
  reference, never the secret.

### 4.1 Built-in provider presets (decision R12)

The Add-provider flow offers a **static, in-code catalog** of the well-known OpenAI-compatible services,
so the user only pastes a key. Tapping a preset prefills the display name and `base_url`; nothing is
persisted until the user saves, so the provider list never carries rows for services they do not use.
Every preset is `kind = OPENAI_COMPATIBLE`.

| Preset | Base URL | Notes |
|---|---|---|
| OpenAI | `https://api.openai.com/v1` | the baseline standard |
| Groq | `https://api.groq.com/openai/v1` | very fast open-weight inference |
| Mistral AI | `https://api.mistral.ai/v1` | Mistral / Pixtral |
| Together AI | `https://api.together.xyz/v1` | large open-model catalog |
| Fireworks AI | `https://api.fireworks.ai/inference/v1` | high-performance open models |
| xAI (Grok) | `https://api.x.ai/v1` | Grok models |
| Google Gemini | `https://generativelanguage.googleapis.com/v1beta/openai` | Google's OpenAI-compatibility layer |
| OpenRouter | `https://openrouter.ai/api/v1` | aggregator / router |
| DeepInfra | `https://api.deepinfra.com/v1/openai` | aggregator |

Presets are **cloud/aggregator only**: no localhost server (Ollama, LM Studio, vLLM) is seeded or
offered — a self-hosted box is added through the always-present **Custom** entry instead. The catalog
lives in `:core:model` as pure data (§5) and is filtered out of the picker once a matching provider is
saved, so a preset is not offered twice.

The catalog is read through a small `RemoteProviderRepository` that mirrors `AppSettingsRepository`
(observe → `Flow`, save → upsert), and is injected into the chat ViewModel alongside the existing
repositories in [AppContainer.kt](../app/src/main/kotlin/com/droidllm/app/AppContainer.kt).

---

## 5. Module layout

| Module | Change |
|---|---|
| `:core:model` | **+** `ChatTarget`, `RemoteProvider`, `RemoteModel`, `Capabilities`, and the **`KnownProvider` preset catalog** (name + base URL, no secrets; R12). |
| `:data:store` | **+** `remote_providers` / `remote_models` entities, DAOs, `RemoteProviderRepository`, migration. |
| `:data:sources` | **+** `RemoteModelsClient` (OkHttp + kotlinx.serialization, like [ModelScopeSource](../data/sources/src/main/kotlin/com/droidllm/data/sources/ModelScopeSource.kt)), reusing the shared `OkHttpClient`. |
| `:engine:remote` | **new** — `RemoteEngine : InferenceEngine` streaming OpenAI SSE → `GenerateEvent`; depends on `:engine:api`, `:core:model`, OkHttp. |
| `:feature:chat` | **+** `ChatBackend` / `LocalChatBackend` / `RemoteChatBackend`; `ChatViewModel` depends on the backend seam and a merged `ChatTarget` list. |
| `:feature:library` | **+** a dedicated **Providers** destination (its own route/screen — not a section inside [SettingsScreen.kt](../feature/library/src/main/kotlin/com/droidllm/feature/library/SettingsScreen.kt)): list/add/edit/remove providers, the Add flow's **preset quick-pick + Custom** (R12), test connection, refresh models. |
| `:app` | Wire the new repository, client, and engines in `AppContainer`; add the `PROVIDERS` nav destination (reached from the chat drawer, alongside **Model repository**) in [MainActivity.kt](../app/src/main/kotlin/com/droidllm/app/MainActivity.kt); pass them to `rememberChatViewModel`. |

`INTERNET` is already required (HF/ModelScope downloads); a **network security config** is the only
manifest addition (§8).

---

## 6. UX flows

1. **Add a provider** (Providers destination → Add): a **preset quick-pick** (R12) lists the known
   services — tapping one prefills the name and base URL — alongside a **Custom** entry. Then paste the
   key and tap "Test connection", which does a `GET {baseUrl}/models`; success lists models, failure
   shows the §3.2 copy. (A self-hosted LiteLLM/vLLM/Ollama box is just a **Custom** provider with its
   `/v1` URL.)
2. **Pick a model**: the chat picker merges local models and remote models into one list, each row
   carrying a **source badge** (device / cloud), matching the existing "Recommended for your device"
   badge convention. Selecting a remote target calls `RemoteChatBackend.open` (no progress bar, no
   memory gate — there is nothing to load).
3. **Chatting**: identical to local — streaming, stop, reasoning collapse, edit/retry, read-aloud,
   usage stats in the header. A remote target declares no context window (R9), so the inspector shows a
   plain usage figure instead of a bar. Remote and local turns share the **same conversation history**
   (decision R11).
4. **Attachments**: the image affordance is offered on a remote target too (no capability gate, R8).
   Images are sent as `data:` URLs; a model without vision returns `RemoteUnsupportedInput`, shown as
   plain copy. Local image/document flows, and the local-only PDF OCR, are unchanged.
5. **Offline / unreachable**: a failed open or first-token failure surfaces the §3.2 banner; local
   models keep working, and the app never blocks on the network for local chats.

### 6.1 Documents on a remote target

The composer's document budget ([ChatViewModel.foldText](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatViewModel.kt))
charges a file against the context window with the fresh/ongoing fractions tuned for on-device KV
memory (65% / 50%). A remote target declares **no window** (decision R9 — remote context is unlimited),
so there is no budget to charge against: the file is folded in untouched, bounded only by a memory
guard on the composer that refuses a file too large to hold rather than truncating it silently. An
over-long prompt is the provider's to report (§3.2). The local fractions are unchanged.

---

## 7. Capabilities, vision, and privacy

- **Vision — pass-through, no detection (decision R8).** The app carries no per-model `supportsVision`
  flag and never probes modality. An attached image is re-encoded from
  [ImagePreparer](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ImagePreparer.kt)'s
  `ChatAttachment.preview` `Bitmap` to JPEG and sent as a `data:` URL (the RGBA `ImageInput` is the
  native contract, not what a server takes). If the model cannot use images, the provider returns an
  error, which maps to `RemoteUnsupportedInput` with plain-language copy (§3.2) — the user gets a clear
  message instead of silence. Local vision is unaffected.
- **Thinking** maps the existing Thinking toggle to the provider's knob (§3); it is shown only when the
  model is flagged `supportsThinking`.
- **PDF OCR stays local-only.** Scans run through the on-device `deepseekocr` projector
  ([ChatViewModel.onAttachPdf](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatViewModel.kt));
  the OCR picker is never offered on a remote target, so a scan never leaves the device.
- **Privacy is explicit and opt-in.** Adding a provider is the consent step; a remote turn's content
  goes to that server and nowhere else. The chat shows a "cloud" badge so the user always knows a reply
  is not local.

---

## 8. Security

- **Transport.** TLS for public hosts. Cleartext is permitted **only** to loopback / private LAN hosts
  (Ollama, LM Studio, a home LiteLLM box) via a `networkSecurityConfig` `domain-config` allowlist —
  never to a public host.
- **Key storage — migrated now (decision R7).** Provider keys and `hfToken` move to Keystore-backed
  encrypted storage; Room holds only a reference to the credential, never the secret. Doing it in this
  work avoids a second migration when more credentials arrive.
- **Logging.** No request bodies or keys in `logcat`; errors carry only the mapped taxonomy (§3.2).

---

## 9. Decisions log

| # | Decision | Rationale |
|---|---|---|
| R1 | Target the **OpenAI Chat Completions** dialect only | One dialect covers OpenAI, LiteLLM, Ollama, LM Studio, vLLM, OpenRouter; native dialects add little for v1 |
| R2 | Reuse `Flow<GenerateEvent>`; **do not** touch `InferenceEngine`'s local contract | The UI already consumes only that stream; the native path stays verified and unchanged |
| R3 | A **`ChatBackend` seam** in the chat layer, not `EnginePlan.Remote` | Keeps the router's pure domain and the engine contract clean (see §2 note) |
| R4 | Remote "load" is a **no-op session** | Nothing to mmap/allocate; no memory gate, no progress bar |
| R5 | Reasoning normalized to in-band `<think>` tags | Reuses [splitAssistantText](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/AssistantText.kt) verbatim; matches the native shim's re-injection |
| R6 | Provider/model catalog cached in Room from `GET /models` | Matches the store-per-source pattern; manual fallback where `/models` is absent |
| R7 | Migrate provider keys **and** `hfToken` to Keystore-backed encrypted storage **now** | Prepares the field for any future credential without a second migration (§4, §8) |
| R8 | Remote vision **pass-through, no detection** | Images are sent as-is; no capability flag, heuristic or probe; a non-vision model's modality error becomes plain copy (§3.2) |
| R9 | Remote context is **unlimited** — no declared window, no document budget | A cloud window costs no local memory and the provider reports its own overflow; the app neither invents a window nor shrinks it (§6.1) |
| R10 | A **dedicated Providers destination**, not a Settings section | Cleaner, leaner than growing the Settings screen (§5, §6) |
| R11 | Remote and local turns share **one conversation history** | The `conversation.modelId` FK becomes a target key so a chat can hold both kinds of turn (§4, §6) |
| R12 | A **built-in preset catalog** of the well-known cloud/aggregator providers, offered as a quick-pick in the Add flow (with a Custom entry; **no** localhost presets) | The user only pastes a key; presets are static and unseeded, so the list stays clean; self-hosted servers are added as "Custom" (§4.1, §6) |

---

## 10. Sequencing

| Phase | Item | Device spike? | Verify |
|---|---|---|---|
| R0 | **Spike**: `RemoteEngine` streaming SSE → `GenerateEvent`, exercised against a LiteLLM proxy **and** Ollama | yes | Tokens stream; cancel stops the call; usage→`Stats`; a `<think>`-emitting model renders its reasoning collapsibly; one image round-trips on a vision model |
| R1 | Domain types + Room tables + `RemoteModelsClient` + **dedicated Providers destination** (+ **preset catalog**, R12) + **key migration (Keystore)** | no | Pick a preset (e.g. OpenAI), paste a key; `/models` lists; keys land in encrypted storage and survive restart |
| R2 | `ChatBackend` seam; merged picker; badges; error taxonomy; stats; reasoning; **images (data: URL)**; **shared conversation history** | no | A remote chat matches a local chat's streaming/stop/edit/retry/read-aloud behaviour; an image round-trips on a vision model and returns the friendly image error on a text-only one; a chat holds both a local and a remote turn |
| R3 | ~~Remote context default 64K + 75% document budget~~ **folded into R2** — a remote target declares no window (R9): documents fold in unchecked and the inspector shows usage without a bar | no | A large document folds into a remote target with no local budget; local fractions unchanged |
| R4 (optional) | Native dialects (Anthropic/Gemini) or richer LiteLLM features (spend, fallbacks surfaced) | no | Only if a gateway does not already cover the need |

**Rules of engagement.** R0 is a **Phase-0 spike** (the project's pattern,
[07-phase0-spike.md](./07-phase0-spike.md)) to de-risk SSE/streaming/reasoning before any UX.
Schema changes are **additive** (new tables + one migration), never a rewrite. The local path must pass
its existing tests unchanged at every phase — the seam is a refactor of `ChatViewModel`, not a
re-implementation.

---

## 11. Resolved questions (review feedback)

All questions from the first review are settled and folded into the decisions log:

- **Keys** → migrate to Keystore-backed encrypted storage **now**, for provider keys and `hfToken`
  alike, to prepare for future credentials (R7).
- **Vision** → **no capability detection/probe**. Images are sent pass-through; a model that cannot use
  them returns an error surfaced as plain copy (R8).
- **Context** → remote declares **no window** (unlimited); a document folds in unchecked and the
  inspector shows usage without a bar (R9). No artificial window is invented.
- **Placement** → a **dedicated Providers destination**, not a Settings section (R10).
- **History** → remote and local turns share the **same conversation history**; the conversation's
  model reference becomes a target key (R11).
- **Presets** → a **built-in quick-pick catalog** of the well-known cloud/aggregator providers, so the
  user only pastes a key. Static and unseeded, with a Custom entry; **no** localhost presets (R12).
