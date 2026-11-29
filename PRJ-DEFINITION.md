# Project Definition: Multi-Source, Vision-Capable On-Device GGUF Runtime for Android 15

> **Revision 2 — 2026-11-28.** Corrects the PrismML quantization facts, fixes the ModelScope API
> details, and records the v1 decisions: **a single native build from the PrismML fork**, vision
> routing reduced to **vision-vs-text + a projector capability gate**, and a **projector allowlist**.
> Companion design docs live in [`docs/`](./docs/). See [§9 Changelog](#9-changelog) for what changed
> from Revision 1.

---

## 1. Core Objective

Build an Android app (min API 35) that **discovers, downloads, imports, and runs GGUF models
locally**, from **Hugging Face**, **ModelScope**, and **user-supplied files on device**. The runtime
supports both **text-only** and **vision-language** GGUF models, and **automatically selects the
correct inference configuration** at load time based on the model's metadata and companion files —
without asking the user to understand quantization types, projector files, or backend forks.

The PrismML "Bonsai" quantization path (`PQ2_0`, `PTQ1_0`, fork-only; and `Q2_0`, which is now
upstream) remains in scope. Because the PrismML fork is a **superset of mainline llama.cpp**, it is
handled as a **build-time choice** rather than a per-model runtime route (see [§3](#3-automatic-engine-selection)).

---

## 2. Model Source Layer

The app does not rely on a single curated catalog. It has a **Source abstraction** with three
implementations, all feeding into the same local model store.

### 2.1 Hugging Face Source

- List `.gguf` files in a repo via the Hub tree API:
  `GET /api/models/{repo}/tree/main?recursive=true`, filtering `.gguf` suffixes. Handle the `Link`
  header for pagination (repos can exceed one page).
- Resolve download URLs via `https://huggingface.co/{repo}/resolve/main/{filename}`.
- Support optional `HF_TOKEN` for gated repos, and surface the license/acceptance requirement before
  download rather than failing at fetch time.
- Where available, use the LFS object's SHA-256 exposed through the `X-Linked-Etag` header for
  integrity verification.

### 2.2 ModelScope Source

- List files via `GET https://modelscope.cn/api/v1/models/{repo_id}/repo/files?Revision=master&Recursive=true`.
- Download via `GET https://modelscope.cn/api/v1/models/{repo_id}/repo?Revision=master&FilePath={file}`
  — **not** HF's `/resolve/main/{file}` pattern. *(Verify both endpoints against the live API before
  implementation; ModelScope's URL scheme has changed historically.)*
- ModelScope acts as a **fallback mirror** for many of the same GGUF repos available on HF; the source
  layer should let the user switch sources when a download is slow or blocked in their region.

### 2.3 Local File Import

- Allow the user to pick a `.gguf` file (and its companion `mmproj-*.gguf`, if applicable) via
  `ContentResolver`.
- Because Android scoped storage prevents direct path access, use **File Descriptor passing** into
  JNI — the pattern used by production Kotlin wrappers to bypass scoped-storage restrictions.
- The import flow must **inspect the file before committing it to the model library**: parse the GGUF
  header for `general.architecture`, quantization type(s), split-file membership, and whether a
  projector is present. If the file is a projector (`general.architecture = clip`, or `clip.*` keys
  exist), prompt the user to pair it with the corresponding language model.

### 2.4 Split / Sharded GGUF

Large models are frequently published as multiple parts (`…-00001-of-00003.gguf`, etc.). The source
layer and import flow must **detect and group** these into a single logical model, and the store must
reference the whole set (see [docs/01-gguf-parser.md](docs/01-gguf-parser.md)).

### 2.5 Unified Local Model Representation

Each model entry in the local library stores:

| Field | Purpose |
|---|---|
| `languageModelPath` | The main GGUF file (or the ordered set of split parts) |
| `splitParts` | Ordered list of part files when the model is sharded |
| `projectorPath` | Optional `mmproj-*.gguf` sidecar |
| `quantizationTypes` | Set of tensor types parsed from the GGUF tensor table (e.g. `Q4_K_M`, `Q2_0`, `PQ2_0`, `PTQ1_0`) |
| `architecture` | `general.architecture` (e.g. `llama`, `qwen2vl`, `gemma3`) |
| `hasVision` | Derived from presence of a **vision-capable** projector (not merely *a* projector) |
| `prismFormats` | `true` if `PQ2_0` / `PTQ1_0` are present. **Informational/compatibility metadata only** — it does not select an engine, since the shipped build is the fork |
| `chatTemplate` | `tokenizer.chat_template`, required for correct prompting |
| `contextLength` | Parsed from `*.context_length` |
| `sha256` | Verified at download or import time |
| `sizeBytes` | Sum of part sizes, for the memory estimator |

> **Correction from Rev 1:** `Q1_0` is a generic upstream GGML type, **not** a Bonsai format. The
> Bonsai ternary formats are `PTQ1_0` (dense trits), `PQ2_0` (2-bit slots), and `Q2_0`. Only
> `PQ2_0`/`PTQ1_0` are fork-only; `Q2_0` runs on stock upstream from release **b11556** onward.

---

## 3. Automatic Engine Selection

This remains the architectural centerpiece: the app reads the model and routes it. The router's
responsibility is **smaller than in Rev 1** because the engine split has been collapsed.

### 3.1 Routing Decision Tree

At load time the app inspects the local model entry and its GGUF metadata:

**Step 1 — Is a projector present, and does it accept images?**

- If `projectorPath` is null → **text path**.
- If a projector is present, inspect its metadata:
  - `general.architecture = clip` (or `clip-vision`), or `general.type` contains `mmproj`/`projector`
    → *a* projector.
  - **Presence alone does not imply vision.** A projector may be **audio-only** (e.g. Ultravox,
    Voxtral). The router checks `clip.projector_type` against the v1 allowlist to confirm vision
    support (see [§4](#4-vision-pipeline-details)).

**Step 2 — Capability gate (v1 allowlist).**

- If `clip.projector_type` ∈ {`qwen3vl_merger`, `qwen2vl_merger`, `gemma3`} → supported vision.
- Otherwise → **refuse with a specific message** (not a generic OOM), and do *not* attempt a
  best-effort load. The gate is a single metadata check and can be widened later without touching the
  engine layer (see [docs/02-router.md](docs/02-router.md)).

**Step 3 — Projector ↔ LM pairing validation.**

- Validate that the projector family is architecturally compatible with the LM architecture before
  load; refuse cross-family pairings (see the risk table in [§7](#7-risks)).

**Step 4 — Select the engine.**

| Vision? | Engine selected | Native backing |
|---|---|---|
| No | `TextEngine` | llama.cpp (fork build) |
| Yes | `VisionEngine` | llama.cpp + `libmtmd` (fork build) |

The engine interface is unified: `InferenceEngine.load(modelEntry, params)` and
`generate(session, input)`, where `input` is either `TextPrompt` or `MultimodalPrompt(text, images)`.
The router returns the correct implementation behind that interface.

Quantization-format compatibility (`Q2_0` / `PQ2_0` / `PTQ1_0`) is **not** a routing axis: it is a
property of the single shipped build (see [§3.2](#32-why-a-single-native-build)).

### 3.2 Why a Single Native Build

Rev 1 proposed four engines backed by **two** native libraries (upstream + Prism fork) to keep the
default APK small. Current facts weaken that design:

- The PrismML fork (`PrismML-Eng/llama.cpp`, branch `prism`) **tracks mainline llama.cpp and adds its
  low-bit formats on top** — it is a **superset**, not a divergent branch. A single fork build runs
  standard GGUF, `Q2_0`, and `PQ2_0`/`PTQ1_0`.
- Two shared libraries exporting the same `llama_*` / `ggml_*` symbols **cannot coexist in one
  process** without symbol collisions; shipping both would require separate processes or symbol
  isolation, and a Play dynamic-feature module would reintroduce the same problem.

Therefore v1 ships **one** native build. Routing collapses to the vision/text dimension, and the
"Prism" dimension becomes a build-time choice. If default-APK size later becomes a hard constraint,
revisit with an isolated-process module — but do not split symbols within one process.

### 3.3 Runtime Fallback

If the router selects `VisionEngine` but `libmtmd` cannot load the projector (e.g. an unsupported
`clip.projector_type` slipping past the gate, or a corrupt `mmproj`), the app must **fail gracefully
with a specific error** — for example: *"This projector type is not yet supported; try a Qwen3-VL,
Qwen2-VL or Gemma3 vision model"* — rather than a generic OOM or a crash. See
[docs/02-router.md](docs/02-router.md) for the full failure catalog.

---

## 4. Vision Pipeline Details

- **Native build**: `libmtmd` must be compiled into the shipped library set. It currently lives at
  `tools/mtmd/` and builds as part of the tools/library set; **confirm the exact CMake option against
  the pinned commit** (the API is documented as experimental and subject to breaking changes).
- **Image input**: decode the image in Kotlin (avoid relying on native image decoders), pass decoded
  RGB pixels into JNI, and let `libmtmd` handle tokenization and cross-attention with the language
  model. This is the pattern used by `llamacpp-jni`, which deliberately keeps image decoding out of
  the native library.
- **Projector pairing**: for HF and ModelScope downloads, the app should **automatically suggest the
  matching `mmproj` file** when the user selects a vision-language model. Repos such as
  `LiquidAI/LFM2.5-VL-1.6B-GGUF` publish the LM and projector as sibling files; the source layer can
  list both and present them as a pair.
- **v1 allowlist**: `clip.projector_type` ∈ {`qwen3vl_merger`, `qwen2vl_merger`, `gemma3`}. Anything
  else is refused with a clear message. This keeps v1 testable against distinct projector families
  while avoiding the churn of committing to every `libmtmd` family. `qwen3vl_merger` is the family
  already verified end-to-end on-device (spike §11.5 C1–C3); the other two are allowlisted but still
  need their fixtures.
- **Context budget**: vision tokens consume context. The generation-parameters UI must expose an
  `--image-max-tokens`-equivalent control (or a sensible default) so users with small-context models
  do not get truncated text.

---

## 5. Architecture Summary

```
┌─────────────────────────────────────────────────────────┐
│                     Android UI (Compose)                │
│  Model browser │ Local library │ Chat (text + image)    │
└────────────────────────┬────────────────────────────────┘
                         │
┌────────────────────────▼────────────────────────────────┐
│              Model Source Layer (Kotlin)                 │
│  HuggingFaceSource │ ModelScopeSource │ LocalFileSource  │
│  → Unified download/import → Local Model Store (Room)   │
└────────────────────────┬────────────────────────────────┘
                         │
┌────────────────────────▼────────────────────────────────┐
│              Engine Router (Kotlin)                      │
│  parse GGUF metadata → vision? → gate → select engine    │
└────────────────────────┬────────────────────────────────┘
                         │
┌────────────────────────▼────────────────────────────────┐
│         Native Runtime — single build (PrismML fork)     │
│   llama.cpp + libmtmd  (TextEngine / VisionEngine)       │
└─────────────────────────────────────────────────────────┘
```

The **GGUF metadata parser** is a small pure-Kotlin component that reads the file header without
loading the full model. It must answer: *architecture, quantization type(s), split membership,
projector type, and whether a projector companion is required*. It is the foundation of automatic
routing and should be built and tested **before** the chat UI. Full spec:
[docs/01-gguf-parser.md](docs/01-gguf-parser.md).

---

## 6. Implementation Phases

### Phase 0 — Feasibility Spike
- Build the pinned PrismML fork with `libmtmd` for `arm64-v8a` and run a **vision-language GGUF**
  (e.g. SmolVLM2 or a small Qwen2-VL) on a physical Android 15 device via ADB, measuring peak RSS
  with and without the projector loaded.
- Separately validate that the GGUF metadata parser can distinguish text vs. vision models and read
  the fork's tensor-type ids.
- **Deliverable**: routing decision tree validated against at least three real model files — a text
  `Q4_K_M`, a vision LM + `mmproj` pair, and a PrismML file (`Q2_0` and/or `PQ2_0`).

### Phase 1 — Source Layer & Model Store
- Implement `HuggingFaceSource`, `ModelScopeSource`, and `LocalFileSource`.
- Build the resumable, SHA-256-verified downloader with foreground-service backing.
- Build the local model store and the GGUF metadata parser (incl. split-file grouping).
- No chat UI; validate imports and downloads through a debug screen.

### Phase 2 — Engine Router & Text Runtime
- Implement the router (Step 1–4 above) and the `TextEngine`.
- Expose the unified `InferenceEngine` API.
- Validate that the router sends a text `Q4` model and a PrismML `Q2_0` text model to `TextEngine`.

### Phase 3 — Vision Pipeline & Chat UI
- Integrate `libmtmd` into the `VisionEngine`.
- Build the chat UI with image attachment, multimodal prompt construction, and vision-aware context
  budgeting.
- Implement graceful failure for unsupported projector types (the allowlist gate).
- Test vision projector types across the allowlist families (`qwen3vl_merger` device-verified;
  `qwen2vl_merger` and `gemma3` once their fixtures land).

### Phase 4 — Hardening & Performance
- 16 KB page-size validation via NDK r28+ and the Play pre-launch report.
- Memory-pressure handling: unload the projector separately from the LM to reclaim the vision
  encoder's memory first.
- Optional: Vulkan offload for the language model while keeping the projector on CPU
  (`--no-mmproj-offload` equivalent) for devices with tight GPU memory.

---

## 7. Risks

| Risk | Mitigation |
|---|---|
| **Projector/LM mismatch** (wrong `clip.projector_type` paired with LM) | Metadata parser validates projector architecture against LM architecture before load; refuse cross-family pairings with a clear message |
| **Audio-only projector mistaken for vision** | The router checks `clip.projector_type` and the allowlist, not merely projector presence |
| **`libmtmd` API churn** (experimental, breaking changes) | Pin a known-good llama.cpp/mtmd commit; encapsulate mtmd behind the JNI boundary; maintain a projector compatibility matrix |
| **Fork vs. mainline drift** | Pin the fork commit; the fork tracks mainline, so re-validate at each bump |
| **ModelScope API instability or regional blocking** | Treat ModelScope as a peer source, not a dependency; fall back to HF or local import; verify endpoints before implementation |
| **Vision models exceed memory on 8 GB devices** | Show estimated RAM (LM + projector + KV cache) before download; recommend smaller vision models; allow projector unload without unloading LM |
| **Untrusted GGUF input parsed natively** | Bound all reads, reject implausible dimension/count values, fuzz the parser, run parsing before committing a file to the library |

---

## 8. Definition of Done for v1

A user can browse GGUF models from **Hugging Face or ModelScope**, or import a `.gguf` file already on
the device (including split models). If the model is a **supported vision model**
(`clip.projector_type` ∈ {`qwen3vl_merger`, `qwen2vl_merger`, `gemma3`}), the app **automatically detects the need for its
`mmproj` projector**, prompts the user to download or attach it, and routes to `VisionEngine`. If the
model uses a PrismML-only quantization (`PQ2_0`/`PTQ1_0`), it simply runs on the shipped fork build and
is labeled accordingly. Unsupported projector types are refused with a specific, actionable message.
**The user never selects an "engine" manually; they only choose a model.** Text-only and vision chats
both stream tokens, and the native libraries pass the 16 KB page-size requirement.

---

## 9. Changelog

**Rev 2 → Rev 1 changes:**
- **Prism facts corrected.** Rev 1 said *"Q1_0 upstream, Q2_0 via PrismML fork"* and set
  `requiresPrismFork` for `Q2_0 / PQ2_0 / PTQ1_0`. Corrected: Bonsai formats are `PTQ1_0`/`PQ2_0`
  (fork-only) and `Q2_0` (upstream from b11556). `Q1_0` is an unrelated upstream type.
- **Engine model changed.** From "four engines / two native libraries" to **one native build
  (superset fork) with `TextEngine` / `VisionEngine`**. Routing is now vision/text + a capability
  gate.
- **ModelScope endpoints corrected** to the `repo/files` + `repo?Revision=…&FilePath=…` scheme.
- **`requiresPrismFork` → `prismFormats`**: informational metadata, not a routing input.
- **Added**: split/sharded GGUF handling, chat-template and context-length fields, license gating,
  the projector allowlist as a first-class gate, and design-doc cross-references under [`docs/`](./docs/).
