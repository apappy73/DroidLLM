# 08 — Post-v1 Improvement Plan

**Status:** draft for review · **Related:** [04-engine-api.md](./04-engine-api.md) (engine surface),
[05-native-build.md](./05-native-build.md) (native flags), [06-ux-flows.md](./06-ux-flows.md) (flows),
[07-phase0-spike.md](./07-phase0-spike.md) (the PrismML fork facts this plan builds on) ·
**Part of:** [PRJ-DEFINITION.md](./PRJ-DEFINITION.md)

## 0. Why this doc exists

The v1 app works end-to-end (engine → router → sources → store → chat/repository/storage/settings), but a
walkthrough as an end user surfaces two moments where the product is weakest: **the first 10 minutes**
(no guidance, no device-fit signal) and **the 30th turn** (re-prefill every turn, no live progress,
CPU-only with the GPU/NPU idle). This plan sequences the fixes by impact, keeping mobile constraints
(RAM, thermals, bandwidth, no server) front and center.

Every native item assumes the pinned PrismML build
(`prism-b12220-41c86f7`, NDK r28c, `GGML_CPU_ALL_VARIANTS`, GPU/NPU backends currently OFF) — see
[05-native-build.md §5](./05-native-build.md) and [07-phase0-spike.md §11](./07-phase0-spike.md).

---

## 1. Sequencing

| Phase | Item | Type | Device spike? | Status |
|---|---|---|---|---|
| A | A1 KV-cache reuse / prefix caching | native | **yes** | Done — 15.2× TTFT drop at turn 15 (§2 A1) |
| A | A2 Live progress (Reading → n tok/s) | Kotlin | no | Done |
| A | A3 Acceleration backend ladder (OpenCL → Vulkan → Hexagon NPU) | native + build | **yes** | Partial — Vulkan experimental (default off), OpenCL dropped, Hexagon deferred; on-device A/B owed (§2 A3) |
| A | A4 "Works on your device" + fits badge | Kotlin | no | Done |
| B | B5 Multi-line composer | Compose | no | Done |
| B | B8 Remote projector auto-pairing | Kotlin | no | Done |
| B | B9 Download resilience (speed/ETA, Wi-Fi-only, disk check, pause/resume, resume-on-launch) | Kotlin + store | no | Done (§3.3) |
| C | C1 Voice input + read-aloud | Compose | no | Done (§4.1) |
| C | C2 Model move / export (unload if loaded) | Kotlin | no | Done (§4.2) |
| C | C3 Thermal / battery awareness | Kotlin | no | Done (§4.3) |
| D | D1 Memory-pressure handling (`ComponentCallbacks2`) | Kotlin + engine | no | Dropped (§5 D1) |
| D | D2 Wire `enableThinking` | native | no | Done — Jinja chat stack on; tri-state `enable_thinking` + Thinking toggle (§5 D2) |
| D | D3 Emit `UnsupportedQuantization` | native | no | Done — ggml "invalid ggml type" mapped to the dedicated error (§5 D3) |
| D | D4 Bypass the memory gate ("Try anyway") | Kotlin | no | Reduced — bypass only, calibration deferred (§5 D4) |
| D | D5 KV-cache quantization | native | no | Done |
| E | E1 User-message edit / copy (user feedback) | Compose | no | Done |

**Rules of engagement**

- A1 and A3 each start with a **Phase-0 device spike**; A1 before D5 (shares the KV/context code),
  A3 is the **acceleration-backend ladder** (§2 / A3) and is independent of D3. D2/D3/D5 share one native
  rebuild with A1/A3.
- A3 consumes the same GGUF on every tier — it must not touch the store, router, parser or projector
  pairing (see the engine verdict in §10).
- Pure-Kotlin items (A2, A4, B5, B8, E1) can proceed in parallel with the spikes.
- **Schema changes stay additive:** each item that needs a column adds a **nullable** one in its own
  migration and never rewrites a row. So far: `MIGRATION_4_5` / `MIGRATION_5_6` (A3),
  `MIGRATION_6_7` (`app_settings.wifiOnly`, B9), `MIGRATION_7_8` (`app_settings.readAloud`, C1),
  `MIGRATION_8_9` (`runtime_settings.kvCache`, D5) and `MIGRATION_9_10`
  (`app_settings.licenseAccepted`, the splash licensing gate). B9's resume-on-launch needs *no* schema
  change (see §3.3).

---

## 2. Phase A — Key changers

### A1. KV-cache reuse / prefix caching  *(highest impact)*

- **Problem:** the engine calls `llama_memory_clear(..., data=true)` at the start of every generate
  (`droidllm_jni.cpp`) and re-sends the full transcript. Every reply **re-prefills the whole
  conversation**, so time-to-first-token grows linearly with chat length on a CPU-only device.
- **Goal:** keep the KV between turns; evaluate only the new suffix; shift the window when full.
- **Approach:** hold a cached token buffer per session. On each `generate`, compute the longest common
  token prefix vs. the previously evaluated sequence, trim the cache to it (seq-rm), eval only the
  remainder. **Disable reuse when the turn carries images** (mtmd chunks break prefix alignment) and
  fall back to a full clear. Add context-shift/rolling window when the window fills.
- **Touches:** [../engine/impl/src/main/cpp/droidllm_jni.cpp](../engine/impl/src/main/cpp/droidllm_jni.cpp),
  [TextEngine.kt](../engine/impl/src/main/kotlin/com/droidllm/engine/impl/TextEngine.kt),
  [VisionEngine.kt](../engine/impl/src/main/kotlin/com/droidllm/engine/impl/VisionEngine.kt),
  [04-engine-api.md §1.1](./04-engine-api.md).
- **Spike:** prove prefix reuse on the REA-NX9; confirm the exact seq-rm API name at the pinned commit;
  keep a stateless fallback path behind a flag. **Done** — the API is `llama_memory_seq_rm` /
  `llama_memory_seq_add` / `llama_memory_can_shift` on the `llama_memory_t` from `llama_get_memory`;
  the stateless fallback is the runtime property `debug.droidllm.kv_reuse=0` (no rebuild needed).
- **Verify:** TTFT on turns 1 / 5 / 15 shows a large, monotonic drop; correctness unchanged.
  **Done** — `KvCacheReuseDeviceTest` (REA-NX9, Ternary-Bonsai-2-4B-PQ2_0, ctx 2048, greedy), same
  15-turn conversation run as a fresh session per turn (baseline) vs. one long-lived session (reuse):

  | turn | baseline TTFT | reuse TTFT |
  |---|---|---|
  | 1 | 2555 ms | 2881 ms |
  | 5 | 13519 ms | 4040 ms |
  | 15 | 37409 ms | 2456 ms |

  Reuse stays flat (≈2.4–4.0 s) while the full re-prefill grows ≈14.6× across the run — a **15.2×
  drop at turn 15** — and every turn's greedy output was bit-identical to the baseline.
- **Risk:** mtmd + prefix interaction; tokenizer drift between turns. Mitigate by comparing the
  template-rendered token ids, not the raw text.

### A2. Live progress — "Reading → Thinking → N tok/s"

- **Problem:** `GenerateEvent.Stats` is emitted only at **finish** (`ChatViewModel.kt`). During prefill
  (and A1 makes this shorter, but it is still seconds) the UI shows nothing until the first token → it
  looks frozen.
- **Goal:** always show that work is happening.
- **Approach:** add `Started(promptTokens)` when prefill begins, and a throttled `Stats`/`Progress`
  during decode (≈ every 250 ms or N tokens, computed on the decode thread). Add `phase`
  (Idle/Reading/Generating) + `liveTokensPerSec` to UI state; render in the chat header.
- **Touches:** [GenerateEvent.kt](../engine/api/src/main/kotlin/com/droidllm/engine/api/GenerateEvent.kt),
  both engines, JNI token callback, [ChatUiState.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatUiState.kt),
  [ChatViewModel.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatViewModel.kt),
  [ChatScreen.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatScreen.kt).
- **Verify:** a `Started` event flips the header to "Reading…"; stats update mid-stream.

### A3. Acceleration backend ladder (OpenCL → Vulkan → Hexagon NPU)

- **Problem:** the engine builds CPU only; `nGpuLayers` is always 0 and `GGML_VULKAN=OFF`. The single
  biggest raw speed lever — the GPU and NPU sitting idle next to the CPU — is unused. Critically, the
  Prism fork **already contains the OpenCL, Vulkan and Hexagon backend source**
  ([07 §11.4](./07-phase0-spike.md#L278-L282)); they are simply not compiled. This is a
  **build + validate + runtime-select** exercise, **not** an engine swap (see the engine verdict in §10).
- **Goal:** a **ladder of ggml acceleration backends**, selected at runtime exactly like the CPU variants
  ([05-native-build.md §5](./05-native-build.md)), all consuming the same GGUF — so the store, router,
  parser and projector pairing are untouched.
- **Backends, in priority order:**

| Tier | Backend | CMake flag | Targets | Notes |
|---|---|---|---|---|
| 1 | Adreno GPU (OpenCL) | `GGML_OPENCL=ON` | Snapdragon | usually beats Vulkan for ggml on Adreno — try this first |
| 2 | Vulkan | `GGML_VULKAN=ON` | Mali / Xclipse / Adreno | the cross-vendor GPU path; needs shader blobs generated at build time |
| 3 | Hexagon NPU | `GGML_HEXAGON=ON` | Snapdragon HTP (v68+) | experimental; runs GGUF directly on the NPU (no QAIRT context binaries) |

- **Approach:**
  - Add a `detect_acceleration_backends()` native helper (mirroring
    `droidllm_load_android_cpu_backend` in `android_cpu_backend.cpp`): probe and score the available
    backends, pick the best, and fall back cleanly.
  - Extend the device profile with a **capability ladder** — `hasOpenCL`, `hasVulkan`, `hexagonVersion` —
    so the router/UI can decide before load.
  - `n_gpu_layers` is already plumbed in the JNI — drive it from the selected backend; auto-pick the layer
    count from the free VRAM / NPU budget.
  - Expose **"Acceleration: Auto / GPU / NPU / CPU"** + a layer knob in Runtime settings (default **Auto**).
  - Per-backend graceful fallback: if a backend fails to init or produces incorrect output, drop to the
    next tier — never crash the session.
- **Touches:** [../engine/impl/src/main/cpp/CMakeLists.txt](../engine/impl/src/main/cpp/CMakeLists.txt),
  a new `android_accel_backend.cpp` (beside
  [android_cpu_backend.cpp](../engine/impl/src/main/cpp/android_cpu_backend.cpp)),
  [../engine/impl/src/main/cpp/droidllm_jni.cpp](../engine/impl/src/main/cpp/droidllm_jni.cpp),
  [EngineParams.kt](../engine/api/src/main/kotlin/com/droidllm/engine/api/EngineParams.kt),
  [RuntimeScreens.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/RuntimeScreens.kt),
  [AndroidDeviceProfile.kt](../app/src/main/kotlin/com/droidllm/app/AndroidDeviceProfile.kt),
  [05-native-build.md](./05-native-build.md).
- **Spikes (Phase 0):**
  - **S-A3a** — Adreno **OpenCL** vs **Vulkan** on the same GGUF; establishes the priority order and the
    shader-build path.
  - **S-A3b** — `ggml-hexagon` experimental load + tok/s + thermal/power on a Snapdragon 8-class device.
  - **S-A3c** — confirm whether the fork's backends support the Prism low-bit kernels (`PQ2_0`/`PTQ1_0`/`pq1_0`);
    if not, GPU/NPU is limited to standard-quant models and the router must reflect that.
- **Verify:** A/B tok/s and `VmHWM` per tier on a 3B standard-quant model; assert no crash and correct
  output on **every** tier; assert a clean fallback when a backend is absent.
- **Risk:** backend kernel coverage for exotic quants (→ S-A3c); Adreno/Mali driver bugs; Vulkan shader
  build friction. Mitigate with tiered fallback and an **Auto** default that prefers the safe tier.
- **Optional shortcut:** evaluate **GenieX** (Qualcomm, BSD-3, Android Maven package) as a
  Snapdragon-only path to Hexagon NPU before hand-rolling `ggml-hexagon` glue — it internally dispatches
  to llama.cpp (GGUF on CPU/GPU/NPU) and still consumes the same GGUF.

- **Progress — Vulkan experimental (implemented):**
  - **S-A3c outcome.** Only **Vulkan** accelerates the fork's low-bit weights (`PQ2_0` / `PTQ1_0`); the
    Adreno OpenCL backend supports `Q1_0` only, and Hexagon has no low-bit Prism types.
  - **S-A3a outcome.** The Vulkan shader-build path is established: the NDK's `glslc.exe` + SPIR-V
    headers generate the shaders, and a host `vulkan-shaders-gen` is built with MSVC through an
    `ExternalProject` (see [05-native-build.md §5](./05-native-build.md)). `DROIDLLM_ANDROID_VULKAN`
    (default ON) produces `libggml-vulkan.so` as a separate loadable module.
  - **Driver outcome (this device).** The Adreno 644 Vulkan driver rejects compute-pipeline creation
    (`createComputePipeline` → `VK_ERROR_UNKNOWN`) even with a minimal create-info, and the resulting
    uncaught `vk::UnknownError` aborts the process. Vulkan therefore stays **compiled but
    experimental**: it is kept out of the default session and never selected automatically.
  - **OpenCL outcome.** Tier 1 was evaluated and dropped. `/vendor/lib64/libOpenCL.so` exists and is
    listed in `/vendor/etc/public.libraries.txt`, yet the app's linker namespace neither searches
    `/vendor/lib64` nor permits that path ("not accessible for the namespace"), so the driver is
    unreachable from an unprivileged app. `hasOpenCL` was removed from the profile.
  - **S-A3b** (Hexagon NPU) is deferred; `hexagonVersion` in the profile reports `null` for now.
  - **Implemented:** `android_accel_backend.cpp` / `droidllm_load_acceleration_backends(bool
    allow_experimental)` (dlopen + `ggml_backend_score`, mirroring the CPU loader) — the experimental
    backends register on demand, when a non-zero `n_gpu_layers` asks for them; the `DeviceProfile`
    capability ladder (`hasVulkan` / `hexagonVersion`); `n_gpu_layers` driven from the runtime setting
    with a CPU drop-down and a CPU retry on a failed offload; the **experimental GPU (Vulkan) toggle**
    in Runtime settings (default **off**, offered only on a device that reports a Vulkan driver, with
    a warning that it can abort the app), which gates every offload, alongside the **Acceleration:
    Auto / GPU / NPU / CPU** selector and layer knob; persisted via DB migrations `MIGRATION_4_5` /
    `MIGRATION_5_6`.
  - **Remaining:** the on-device A/B tok/s and `VmHWM` per tier (§ **Verify** above), on a device whose
    driver tolerates the module — run the GPU leg of `AccelerationDeviceTest` explicitly with
    `-e droidllm.gpu true`.

### A4. "Works on your device" discovery + fits badge

- **Problem:** the app knows the device RAM and owns a memory estimator, but uses neither to *suggest*
  anything. A new user faces an empty chat and a bare "gguf" search.
- **Approach:** new `ModelRecommender` in `:core:model`: given `DeviceProfile`, filter a curated starter
  list (small text models + one small VLM) via `MemoryEstimator` and return "fits / needs ~X GB". Show a
  **Recommended** section on the empty repository/library, a fits badge per remote row, and estimated RAM
  in the file dialog before download. Add real sort (downloads/size) where the source supports it.
- **Touches:** new `core/model/ModelRecommender.kt`,
  [ModelRepositoryScreen.kt](../feature/library/src/main/kotlin/com/droidllm/feature/library/ModelRepositoryScreen.kt),
  [LibraryViewModel.kt](../feature/library/src/main/kotlin/com/droidllm/feature/library/LibraryViewModel.kt),
  [MemoryEstimator.kt](../core/model/src/main/kotlin/com/droidllm/core/model/MemoryEstimator.kt).
- **Verify:** unit-test the recommender against 4 / 8 / 12 GB profiles.

---

## 3. Phase B — selected UX essentials

### 3.1 B5. Multi-line composer

- **Problem:** the input is `singleLine = true` — writing a real prompt on a phone is painful.
- **Approach:** `singleLine = false`, `maxLines ≈ 5`, auto-grow; keep `adjustResize` so it stays docked;
  Send remains the button.
- **Touches:** Composer in [ChatScreen.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatScreen.kt).
- **Verify:** 5-line prompt with keyboard open — composer grows, transcript stays visible.

### 3.2 B8. Remote projector auto-pairing

- **Problem:** the remote file dialog lists `mmproj` files but the user must find and fetch the matching
  one by hand; docs promised the sibling would be preselected.
- **Approach:** detect a vision repo, resolve the matching `mmproj` via `RemoteProjectorPairing`, download
  it alongside the LM, then link with the existing `attachUnpairedProjectors`. Offer a combined
  "Download model + projector" row in the dialog.
- **Touches:** [LibraryViewModel.kt](../feature/library/src/main/kotlin/com/droidllm/feature/library/LibraryViewModel.kt),
  [RemoteProjectorPairing.kt](../data/sources/src/main/kotlin/com/droidllm/data/sources/RemoteProjectorPairing.kt),
  [ModelRepositoryScreen.kt](../feature/library/src/main/kotlin/com/droidllm/feature/library/ModelRepositoryScreen.kt),
  store attach/`markReadyIfComplete`.
- **Verify:** pick a vision LM → both files download, model loads with vision enabled.

### 3.3 B9. Download resilience UX

| Sub-item | Change | Touches |
|---|---|---|
| Speed / ETA | compute bytes/sec from poll deltas; add to progress + notification | LibraryViewModel, DownloadService |
| Wi-Fi-only | new `app_settings.wifiOnly` (+ ConnectivityManager gate before start) | AppSettings, DownloadService, SettingsScreen, **MIGRATION_6_7** |
| Disk pre-check | compare `expectedSizeBytes` to free space before start → friendly error | FileDownloader, LibraryViewModel |
| Pause / Resume | treat PAUSED as resumable (not error); Resume re-issues the service (Range resume already works) | LibraryViewModel, FileDownloader |
| Resume-on-launch / no stuck rows | rebuild the request from the job row + file and restart; demote orphaned `RUNNING` jobs to PAUSED | LibraryViewModel `reconcileActiveDownloads` |

- **No schema change for resume:** `download_jobs.sourceUrl` + `files.localPath` / `sha256` / `sizeBytes`
  already carry everything to rebuild a request; the HF token is re-derived from the source.
- **Implemented.** *Speed / ETA* is derived from job-row poll deltas and shown in both the library
  (`DownloadProgress.bytesPerSecond` → `2.4 GiB of 4.0 GiB · 8.5 MiB/s · 3m 12s left`) and the
  notification. *Wi-Fi-only* is the new `app_settings.wifiOnly` preference (`MIGRATION_6_7`, nullable
  so an existing row reads back as *off*), exposed as a Settings switch and enforced by a
  `ConnectivityManager` gate before a transfer starts. The *disk pre-check* lives twice — a
  user-facing refusal (`LibraryViewModel.transferBlocked`) before the model row exists, and a
  library-level safety net (`FileDownloader.requireFreeSpace` → `InsufficientStorageException`) before
  any network work. *Pause / Resume* replaces the old *Cancel*: the notification action pauses
  `modelId`'s transfer (a stale action intent is a no-op), `FileDownloader` leaves the job row
  `PAUSED`, and the library offers **Resume**, which re-issues the service. `reconcileActiveDownloads`
  runs once at startup, demotes an orphaned `RUNNING` row to `PAUSED` and restarts it from its partial
  file; a restart that is refused leaves the row `PAUSED` with its Resume action rather than looking
  stuck. `ACCESS_NETWORK_STATE` was added to the manifest for the transport check.
- **Verify.** `FileDownloaderTest` adds the storage refusal (no request, no job row);
  `DownloadServiceTest` drives the pause action to a `PAUSED` row and a "Download paused"
  notification; `AppSettingsRepositoryTest` round-trips `wifiOnly` and checks a token save no longer
  clobbers it.

---

## 4. Phase C — mobile-native wins

### 4.1 C1. Voice input + read-aloud

- **Approach:** mic button in the composer launching `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` (system
  activity → **no RECORD_AUDIO permission needed**); result appends to the input. Add "Read aloud" on
  assistant messages via `TextToSpeech`.
- **Touches:** [ChatScreen.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatScreen.kt),
  [ChatViewModel.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatViewModel.kt), small helper.
- **Verify:** dictation inserts text; TTS speaks a reply; clean no-op where unsupported.
- **Implemented.** The composer's mic button launches `RecognizerIntent.ACTION_RECOGNIZE_SPEECH` and
  appends the transcript — a system activity, so no `RECORD_AUDIO` permission. Read-aloud is the
  `app_settings.readAloud` preference (`MIGRATION_7_8`, nullable so an existing row reads back as
  *off*), exposed as a Settings switch, and a per-message Speak/Stop action; a lean `SpeechController`
  streams a reply sentence-by-sentence through `TextToSpeech` and is built lazily, so nothing is
  allocated until a reply is actually spoken. Each reply's language is detected (non-Latin scripts by
  Unicode range, Latin languages by a compact common-word score, restricted to the languages that
  have an installed on-device voice) so an English answer is not read with the device's accent; the
  device locale is the fallback when the language is ambiguous or its voice is not installed.

### 4.2 C2. Model move / export (unload when needed)

- **Problem:** a multi-GB download cannot be backed up or moved off-device.
- **Approach:** `ACTION_CREATE_DOCUMENT` + `ContentResolver.openOutputStream` to copy; **unload first if
  the model is loaded** (mmap holds the file) by reusing the existing `beforeRemovingModel` release path.
  Export all parts for split models. Offer **Export** (copy) and **Move** (copy → verify → remove).
- **Touches:** [LibraryViewModel.kt](../feature/library/src/main/kotlin/com/droidllm/feature/library/LibraryViewModel.kt),
  [StorageManagerScreen.kt](../feature/library/src/main/kotlin/com/droidllm/feature/library/StorageManagerScreen.kt),
  repository row, [ChatViewModel.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatViewModel.kt).
- **Verify:** export a loaded model → assert unload happened, file copied, model still loadable.
- **Implemented.** Each library row gains **Export** and **Move**. The destination is a SAF *folder*
  (`ActivityResultContracts.OpenDocumentTree`) rather than a single document, because a split model is
  several shards that each need their own name; `LocalFileSource.exportTo` writes them with
  `DocumentsContract.createDocument` + `openOutputStream`, stream-copying one MiB at a time. The row
  is released first — the route reuses `ChatViewModel.beforeRemovingModel` — so an `mmap`'d model is
  unloaded before its file is touched. **Move** deletes the app-owned originals and the row only after
  every file has landed, so a copy that fails part-way leaves the library intact; a SAF-imported
  document is never deleted (`docs/03-sources-and-store.md` §4).

### 4.3 C3. Thermal / battery awareness

- **Approach:** a `ThermalMonitor` (PowerManager thermal-status listener + BatteryManager). On severe
  throttling or low-battery-unplugged: reduce decode threads for subsequent loads and surface a plain
  notice; optionally pause long generations.
- **Touches:** app-level monitor, [ChatViewModel.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatViewModel.kt),
  [RuntimeScreens.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/RuntimeScreens.kt).
- **Verify:** simulate a thermal callback → notice shown + threads reduced.
- **Implemented.** `ThermalState` / `ThermalPressure` live in `:core:model`; the `ThermalMonitor`
  interface in `:feature:chat` is implemented by `AndroidThermalMonitor` in `:app` (a
  `PowerManager.addThermalStatusListener` for heat plus a sticky `ACTION_BATTERY_CHANGED` receiver for
  the low-battery-unplugged flag), owned for the process lifetime by `AppContainer`. `ChatViewModel`
  collects the reading, and while `throttled` it caps the decode threads of *subsequent* loads at a
  small constant (never raising the user's own limit) and sets `ChatUiState.thermalNotice`, shown as a
  plain "Running reduced" card on the runtime screen.

---

## 5. Phase D — risks / robustness

### D1. Memory-pressure handling (`ComponentCallbacks2`)

- **Status: Dropped.** Nothing in the app responds to memory pressure today (no `ComponentCallbacks2`
  anywhere), so a backgrounded app with a model resident can be killed by the OS. For a foreground chat
  tool that costs a **reload**, not correctness — the user reopens and loads again — so it is not worth
  the surface area now. The design below is kept in case it bites later.
- **Would-be problem:** the projector-unload-on-pressure design ([00-architecture.md §4](./00-architecture.md))
  is documented but **unwired**; a loaded model competes with the OS and risks a kill.
- **Would-be approach:** register `ComponentCallbacks2` in the Application; on `onTrimMemory(TRIM_MEMORY_RUNNING_*)`
  unload the projector first (already supported), then trim KV / unload the LM as a last resort.

### D2. Wire `enableThinking`

- **Problem:** declared in `SamplingParams` but never reaches native — reasoning models can't be toggled
  even though `<think>` rendering exists.
- **Approach:** pass through `NativeBridge` → JNI → `chat_template_kwargs`; add a **Thinking** toggle for
  supporting models.
- **Touches:** [EngineParams.kt](../engine/api/src/main/kotlin/com/droidllm/engine/api/EngineParams.kt),
  [NativeBridge.kt](../engine/impl/src/main/kotlin/com/droidllm/engine/impl/NativeBridge.kt), JNI, chat UI.
- **Status: Done.** The shim now renders prompts through the fork's **Jinja chat stack** instead of the
  legacy `llama_chat_apply_template` chain: the CMake build enables `LLAMA_BUILD_COMMON` and the shim
  calls `common_chat_templates_init` / `common_chat_templates_apply`, whose `common_chat_templates_inputs`
  carry `enable_thinking`. The parsed templates are cached on the session (one compile per model +
  override), so the per-turn cost is unchanged. `SamplingParams.enableThinking` is **tri-state**
  (`null` leaves the model's own default, `false` disables, `true` forces) and is threaded
  Kotlin → `NativeBridge` → JNI. A new `Session.supportsThinking` probe
  (`common_chat_templates_support_enable_thinking`) drives a **Think before answering** switch in the
  **Response controls** dialog, shown only on a model whose template actually honours the flag and
  placed above the sliders so it stays visible without scrolling.
  Unlike the legacy chain, the Jinja stack also *pre-fills* the reasoning opener: the Qwen3.5 template
  writes the opener into the generation prompt while thinking is on, so the model's own stream carries
  no `<think>` and its reasoning would surface as the answer. The shim detects a rendered prompt that
  ends in the template's `thinking_start_tag` and re-injects that tag at the head of the stream, so the
  app's `<think>` split keeps routing the reasoning to the collapsed section.

### D3. Emit `UnsupportedQuantization`

- **Problem:** `UnsupportedQuantization` is declared but never produced; a truly unsupported model fails
  as a generic `LoadFailedModel`.
- **Approach:** at load, if tensor types are unrecognized by the build, return a dedicated native code
  mapped to `UnsupportedQuantization` (tensor-type-id based, per
  [01-gguf-parser.md](./01-gguf-parser.md) findings).
- **Touches:** [EngineError.kt](../engine/api/src/main/kotlin/com/droidllm/engine/api/EngineError.kt),
  JNI status codes, [NativeBridge.kt](../engine/impl/src/main/kotlin/com/droidllm/engine/impl/NativeBridge.kt).
- **Status: Done.** ggml reports an unknown tensor type during load with the deterministic log line
  `tensor '%s' has invalid ggml type %d. should be in [0, %d)` (`ggml/src/gguf.cpp`). The shim already
  captures native log lines into a tail buffer, so on a load failure it scans that tail for
  `has invalid ggml type` and returns the dedicated native code `-4`, which Kotlin maps to
  `EngineError.UnsupportedQuantization` — a message that says the file is newer than the runtime, so no
  retry will help.

### D4. Bypass the memory gate ("Try anyway")  *(calibration deferred)*

- **Status: reduced scope.** The router **hard-refuses** a model the estimate cannot fit — it returns
  `EnginePlan.Unsupported(InsufficientMemory)` before any load, so there is no "load test" the user can
  run. Ship only the **Try anyway** escape hatch: when the router refuses for want of memory, let the
  user load past the gate with a warning, so the app stays usable on a model the (conservative)
  estimate wrongly rejects. Genuinely unsupported models stay refused.
- **Deferred:** calibrating the flat per-token KV constant in [MemoryEstimator.kt](../core/model/src/main/kotlin/com/droidllm/core/model/MemoryEstimator.kt)
  on real devices — nice-to-have, and now interacting with D5 (the estimator still assumes F16 KV, so a
  quantized cache fits more than the gate predicts).
- **Problem:** the flat per-token KV constant is uncalibrated, so [ModelRouter.kt](../core/model/src/main/kotlin/com/droidllm/core/model/ModelRouter.kt)
  hard-refuses models that might fit.
- **Approach:** thread a `tryAnyway` flag from the error surface through `ChatViewModel.load` so the
  router skips the `InsufficientMemory` gate (still honoring the capability gates — split, projector,
  arch).
- **Touches:** [ModelRouter.kt](../core/model/src/main/kotlin/com/droidllm/core/model/ModelRouter.kt),
  [ChatViewModel.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatViewModel.kt),
  [ChatUiState.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatUiState.kt), error banner.
- **Verify:** a refused model offers **Try anyway**; forcing it proceeds to load and either runs or fails
  with a real load error, while a truly unsupported model still shows the capability message.

### D5. KV-cache quantization (`pq2_0m`)

**Status: Done.** Landed the KV-cache preset end to end. `KvCacheType { F16, Q8_0, PQ2_0M }` was added
to [EngineParams.kt](../engine/api/src/main/kotlin/com/droidllm/engine/api/EngineParams.kt) and threaded
through the JNI (a positive id sets `ctx_params.type_k` / `type_v`, `0` leaves the F16 default). The
domain exposes `KvCacheMode { F16, Q8_0, PQ2_0M }` in
[RuntimeSettings.kt](../core/model/src/main/kotlin/com/droidllm/core/model/RuntimeSettings.kt), persisted
in the runtime-settings row (`MIGRATION_8_9`) and surfaced as a **Save memory** card in the runtime
screen; [ChatViewModel.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatViewModel.kt)
maps the preset onto `LoadParams.kvTypeK` / `kvTypeV`. F16 (default) leaves the engine untouched.

- **Approach:** add `kvTypeK` / `kvTypeV` to `LoadParams` → context `type_k` / `type_v`. Default the
  "Save memory" preset to the fork's **`pq2_0m`** 2-bit KV type (new at `prism-b12220-41c86f7`;
  `-ctk pq2_0m -ctv pq2_0m`, 22–44% smaller than `q4_0`), with `Q8_0` as a conservative fallback.
  Roughly doubles usable context on 8 GB devices.
- **Touches:** [EngineParams.kt](../engine/api/src/main/kotlin/com/droidllm/engine/api/EngineParams.kt),
  [NativeBridge.kt](../engine/impl/src/main/kotlin/com/droidllm/engine/impl/NativeBridge.kt),
  `droidllm_jni.cpp`, [RuntimeSettings.kt](../core/model/src/main/kotlin/com/droidllm/core/model/RuntimeSettings.kt),
  [RuntimeScreens.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/RuntimeScreens.kt).
- **CPU support confirmed:** the device spike (`AccelerationDeviceTest`, REA-NX9, Android 15) loaded the
  same model with `kv_type_k=1/8/145` (F16 / Q8_0 / PQ2_0M) on the CPU path and generated 34 tokens on
  each leg — so `pq2_0m` runs on the CPU, and the fallback to `Q8_0` is not needed.
- **Caveats:** `pq2_0m` is Prism-only and needs flash attention for a quantized V cache; the JNI keeps
  `LLAMA_FLASH_ATTN_TYPE_AUTO`, which auto-enables it. A quantized cache trades a little quality for a
  lot more context, hence the preset is opt-in and defaults to F16.

---

## 6. Phase E — user feedback

### E1. User messages can't be edited / copied

- **Confirmed:** the Copy/Retry action row renders only for assistant turns; user bubbles have no actions
  and the custom markdown text is not freely selectable.
- **Approach:**
  1. **Copy** on user messages (same button pattern).
  2. **Edit & resend**: seed the composer, and on send trim from that turn forward — reuse the existing
     `deleteMessagesFrom` (retry) logic.
  3. Make bubble text selectable (`SelectionContainer`) so substrings can be copied.
- **Touches:** [ChatScreen.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatScreen.kt),
  [ChatViewModel.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatViewModel.kt),
  [ChatUiState.kt](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatUiState.kt).
- **Note:** small; bundle with B5 (same composer/bubble area).

---

## 7. Verification strategy

| Layer | Method |
|---|---|
| Engine (native) | on-device spike + A/B meminfo (`VmHWM`), TTFT, decode tok/s — same instrumentation as [07 §6](./07-phase0-spike.md) |
| Router / estimator / recommender | pure JVM unit tests against 4/8/12 GB profiles |
| Sources / store | Robolectric with a real in-memory Room DB (migrations, pause/resume, stale-job demotion) |
| UI | Compose UI tests for composer, progress phases, message actions |

Device matrix: reuse [07 §5](./07-phase0-spike.md) (midrange 8 GB primary; a 16 KB-page device still owed).

---

## 8. Open questions (resolve in the A1/A3 spikes)

1. Exact seq-rm API name / signature at `prism-b12220-41c86f7`.
2. Whether prefix reuse and mtmd image chunks can coexist (plan assumes: no → disable during vision).
3. **A3 ladder:** OpenCL vs Vulkan priority on Adreno (S-A3a) and the Vulkan shader-generation path for
   this fork.
4. **A3 ladder:** whether the fork's GPU/NPU backends support the Prism low-bit type kernels
   (`PQ2_0`/`PTQ1_0`) or only standard types (S-A3c) — if not, offload is limited to standard-quant models.
5. **A3 ladder:** `ggml-hexagon` viability + `GGML_HEXAGON_*` env knobs / HTP arch versions (S-A3b), and
   whether GenieX is a cheaper integration path than hand-rolled Hexagon glue.
6. Calibrated KV bytes/token per quant type (feeds D4 and D5).

---

## 9. Definition of done (per item)

- Behaviour implemented on a real device (or covered by a test where device-free).
- User-facing strings are plain language (no raw exceptions).
- New/changed behaviour documented in the relevant `docs/` file.
- No regressions in the existing Robolectric/Compose test suites.

---

## 10. Appendix — engine alternatives considered

The question "could we run a better engine than the Prism fork?" was evaluated. **Verdict: keep the
llama.cpp/ggml family and add acceleration backends (A3), rather than swap engines.** The reason is that
GGUF is the product's contract — the [parser](./01-gguf-parser.md), router, projector pairing,
chat-template-from-metadata and the whole "search HF/ModelScope, download any GGUF" flow all rest on it.
Every non-llama.cpp engine replaces GGUF with its own format and would gut that moat for speed we can
largely obtain from *inside* the same runtime (the fork already ships the backend source).

| Engine | Format | Android acceleration | Why not as the core |
|---|---|---|---|
| **llama.cpp / ggml** (Prism sits here) | GGUF | CPU, Vulkan, Adreno OpenCL, Hexagon NPU (exp.) | — the backbone |
| **GenieX** (Qualcomm, BSD-3) | GGUF + QAIRT bundles | Hexagon NPU / Adreno GPU / CPU | Snapdragon-only; useful as A3's optional NPU shortcut |
| **ExecuTorch** (Meta) | `.pte` | QNN (Snapdragon), XNNPACK CPU, MediaTek | second format + export pipeline |
| **MLC-LLM** | `.mlc` (compiled) | OpenCL/Vulkan/Adreno, per-device compile | second format; curated catalog |
| **LiteRT-LM** (Google; MediaPipe LLM successor) | `.task` / LiteRT | NPU + GPU, speculative decode | Gemma-centric catalog |
| **MNN** (Alibaba) | MNN quant | NNAPI / OpenCL / Vulkan | second format; curated catalog |
| **ONNX Runtime GenAI** | ONNX | QNN / XNNPACK EP | second format |
| ~~MediaPipe LLM Inference~~ | — | — | deprecated on Android → LiteRT-LM |

**Two structural facts:**

1. **The fork already contains the backends** (Vulkan, OpenCL, Hexagon — [07 §11.4](./07-phase0-spike.md#L278-L282));
   A3 is therefore build + validate + runtime-select, not a port.
2. **NPU is vendor-locked** — Snapdragon → Hexagon/QNN, MediaTek → NeuroPilot/ExecuTorch. There is no
   single cross-vendor NPU path, so a llama.cpp core + per-vendor backend ladder is the correct mobile
   architecture, not a compromise.

**Fork-vs-upstream tension (track it).** The gap narrowed sharply in late 2026: **Bonsai 2 model support
is merged upstream** (ggml-org #29600, Oct 2026) and the blockwise Hadamard (FWHT) kernels are upstream
for CPU, CUDA, Metal, Vulkan and SYCL. **`Q2_0` files already run on stock llama.cpp from `b11556`**
(upstream ≈ Prism on `Q2_0` — mean KL 3.6e-4, 109 vs 150 tok/s on H200). **`PTQ1_0` upstream support is
under review (#29672); `PQ2_0` remains Prism-only.** So the fork's remaining differentiators are the
ternary/2-bit weight types (`PTQ1_0`/`PQ2_0`) plus the newer `pq1_0`/`pq2_0m`. Options, in order of
preference: (a) keep Prism and add the backends it already ships (A3) — lowest effort; (b) track a newer
upstream base and carry only the ternary types as a patch set — now more viable given upstream `Q2_0` +
FWHT; (c) dual-load (Prism for ternary, upstream for standard quants). Decide after S-A3a/S-A3c.

**Secondary engines (ExecuTorch / LiteRT-LM / MLC) are a future *optional, curated* NPU path** for a
handful of hero models — a deliberate second pipeline, never the core — and only if benchmarks justify
maintaining a second model format.
