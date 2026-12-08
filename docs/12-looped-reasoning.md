# 12 — Looped Reasoning (runtime loop sidecar)

**Status:** assessment for review · **Related:** [05-native-build.md](./05-native-build.md) (fork pin +
patches), [02-router.md](./02-router.md) (projector pairing matrix), [04-engine-api.md](./04-engine-api.md)
(loadModel / loadProjector), [08-improvement-plan.md](./08-improvement-plan.md) (memory estimator) ·
**Part of:** [PRJ-DEFINITION.md](./PRJ-DEFINITION.md)

Assesses adding **latent-depth looping** (the "loop sidecar" feature) so a frozen model can run its middle
layers for several passes and spend fewer visible thinking tokens. Trigger: the community artifact
[`iamkrazee/Looped-Bonsai2.5-27b-sidecar`](https://huggingface.co/iamkrazee/Looped-Bonsai2.5-27b-sidecar).

---

## 1. What "loop" actually is here

Two **different** mechanisms are both called "loops" in the wild; only the second is what the Bonsai
sidecar needs. Do not conflate them.

| | GGUF-native `num_loops` | Runtime loop sidecar (`--loop-sidecar`) |
|---|---|---|
| Where the loops live | Inside one GGUF (weights shared across loop slots) | A **separate** small GGUF applied at load |
| Metadata | `<arch>.num_loops`, `<arch>.skip_loop_final_norm` | sidecar GGUF's own metadata |
| Runtime flag | none (arch property) | `--loop-sidecar <file>` + `--loop-passes N` |
| Precedent in our tree | `nanbeige`, `hrm_text` | **absent** |
| Target here | not this | **this** |

### 1.1 The looped-adapter design (source: `sliderforthewin/Looped-Qwen3.8-27B`)

- Base `Qwen3.8-27B` is **frozen**; it is *not* a looped transformer (64 layers, 14 tensors each, no
  shared storage).
- A ~62.8M-param adapter wraps the **middle layers `24..39`**: a per-pass `gated_workspace`
  (`WorkspaceEntry` + `CrossPassMixer` + pass-gated rank-16 LoRA). "Pass" = `T`.
- Runtime-switchable depth: `T=1` is bit-identical to stock; `T=2` -> ~80 effective layers; `T=3` -> ~96.
- Reported benefit: ~53%-69% fewer `<think>` tokens at ~99% tok/s parity (paired with a native MTP head).
- The GGUF sidecar is that adapter converted to GGUF (346 F32 + 336 F16 tensors, 168.88 MiB), and is
  **quant-agnostic** (declared to work with `PTQ1_0` and `PQ2_0`, i.e. PrismML's Bonsai low-bit types).

### 1.2 How the engine runs it

`llama-server ... -m <base>.gguf --loop-sidecar <sidecar>.gguf --loop-passes 2` re-runs the wrapped middle
block stack `T` times, mixing state across passes through the sidecar's gated adapter. The base weights are
untouched, so the sidecar is a drop-in that pairs with any compatible base.

## 2. Fork availability check (the question asked)

**Verdict: our fork pin does *not* have it, and no release of it exists.**

- The feature is **PrismML-Eng/llama.cpp PR #509** (`feat/looped-qwen35`), **open and unmerged**
  (created 2026-12-03; +1314/-86 across 21 files; branch head `654973fe`). The model card states stock
  `llama.cpp` "does not support `--loop-sidecar` until PR #509 is merged".
- No prebuilt release / no CI artifacts exist for it.
- Our pin is `prism-b12220-41c86f7` (commit `41c86f7`, Nov 24 2026) — **earlier** than the PR, and the
  fetched fork tree under `engine/impl/build/thirdparty/llama.cpp` contains **no** `loop-sidecar`,
  `loop_passes`, or `--loop-sidecar` symbol anywhere (`common/arg.cpp` has zero `loop` matches).
- What our tree *does* contain is the unrelated machinery, so nothing is reusable as-is:
  `LLM_KV_NUM_LOOPS` / `LLM_KV_SKIP_LOOP_FINAL_NORM` (used only by `src/models/nanbeige.cpp`),
  `LLM_ARCH_HRM_TEXT` looped H/L stacks (`src/models/hrm-text.cpp`), and generic LoRA adapters
  (`llama_adapter_lora_init*`, `llama_set_adapters_lora`).

So the path is the **established strategy**: keep the pinned fork and carry PR #509 as a **new port
patch**, applied after the existing three — exactly as `lfm3` / `unlimited-ocr2` / `minicpm5-moe` are
handled ([05-native-build.md](./05-native-build.md) §1).

## 3. What we need to add

### 3.1 Native (fork patch)

- New `engine/impl/llamacpp-patches/loop-sidecar.patch`, ported from the PR #509 branch, applied
  sequentially after `minicpm5-moe.patch` in [build.gradle.kts](file:///f:/TraePjt/DroidLLM/engine/impl/build.gradle.kts#L114-L118).
- It introduces: the `--loop-sidecar` / `--loop-passes` options; a sidecar-GGUF loader; the per-pass
  gated-workspace graph applied to the `qwen35` middle layers. Graph helpers must be adapted to the fork's
  `llm_graph_context` signatures (the NVFP4 `*_s` weight-scale args), the same adaptation the other three
  patches already do.
- If the PR exposes a cparams field (e.g. `n_loop_passes`) it lands in `include/llama.h`; if it is
  load-time only, no public API change is needed. Confirm in Phase 0.
- Re-validate: applies cleanly on the pinned tree, NDK r28c build, **16 KB** LOAD alignment, no symbol
  clash with the existing patches.

### 3.2 Engine API / JNI

- Add **`NativeBridge.attachLoopSidecar(handle, paths, descriptors, passes)`** (mirrors `loadProjector`)
  rather than growing `loadModel`. Keeps `loadModel`'s parameter list stable and lets passes be a
  per-session setting.
  - `paths`/`descriptors` follow the scoped-storage contract: open with `dup()` + `fdopen()` in JNI,
    same as the base model ([droidllm_jni.cpp](file:///f:/TraePjt/DroidLLM/engine/impl/src/main/cpp/droidllm_jni.cpp#L819)).
  - Guard with the project's try/catch JNI wrapper + RAII; reset cancel flags.
- `LoadParams` / `EngineParams`: carry the sidecar location(s) and `loopPasses` (`1` default = off).
- `ModelFileLocator` reuses the existing descriptor resolution.

### 3.3 Data & pairing

- New `FileRole.LOOP_SIDECAR` ([FileRole.kt](file:///f:/TraePjt/DroidLLM/core/model/src/main/kotlin/com/droidllm/core/model/FileRole.kt)).
- A **`LoopSidecarPairing`** as the single source of truth (mirroring
  [ProjectorPairing.kt](file:///f:/TraePjt/DroidLLM/core/model/src/main/kotlin/com/droidllm/core/model/ProjectorPairing.kt)):
  a sidecar pairs with `qwen35` bases (Qwen3.8-27B / Bonsai 2.5-27B, 64 layers, 5120-dim) and is
  quant-agnostic.
- The sidecar is **optional**: [ModelState.READY](file:///f:/TraePjt/DroidLLM/core/model/src/main/kotlin/com/droidllm/core/model/ModelState.kt)
  must not require it.
- `core/gguf` must parse the sidecar's metadata without error; add a fixture under
  `testdata/fixtures/`.
- Download/import path to associate a sidecar file with a base model and clean it up on delete
  (`StorageMaintenance`).

### 3.4 Runtime & UI

- A setting for internal passes (`1`/`2`/`3`) gated like the experimental Vulkan toggle, with **friendly
  labels** ("Internal passes" / "Latent depth"), never the word "loop".
- `MemoryEstimator` must account for the adapter (~169 MB) plus the extra KV slots / graph scratch from
  `T` passes, and clamp context accordingly
  ([MemoryEstimator.kt](file:///f:/TraePjt/DroidLLM/core/model/src/main/kotlin/com/droidllm/core/model/MemoryEstimator.kt)).
- Thread the setting through `ChatBackend` -> `LoadParams`.

### 3.5 Tests

- `core:gguf` — sidecar fixture parses.
- `core:model` — `LoopSidecarPairingTest` (matrix + quant-agnostic cases).
- `engine:api`/`engine:impl` — contract + JVM tests for attach/passes.
- `engine:impl` androidTest — on REA-NX9: load `Ternary-Bonsai-2.5-27B-PTQ1_0` + sidecar, generate at
  `T=1` vs `T=2`, capture tok/s and peak RSS.

## 4. Action plan

**Phase 0 — spike (de-risk before any downstream work).**
Fetch the PR #509 branch, drop it in as a patch, build the engine with `--rerun-tasks`, and prove on
REA-NX9 that a `qwen35`/Bonsai base + sidecar loads and generates. Measure `T=1` vs `T=2` tok/s, peak RSS,
and (if measurable) think-token count. Produce a go/no-go and the confirmed PR surface (cparams vs
load-time, supported archs, MTP dependency).

**Phase 1 — native.** Finalize `loop-sidecar.patch`; adapt graph helpers to the fork's signatures; keep
16 KB alignment.

**Phase 2 — engine API/JNI.** `attachLoopSidecar` + `LoadParams` plumbing; JNI guards; tests.

**Phase 3 — app data.** `FileRole.LOOP_SIDECAR`, `LoopSidecarPairing`, gguf fixture, import/download and
storage cleanup.

**Phase 4 — UI + estimator.** Passes setting (gated, friendly label), `MemoryEstimator` update, chat
plumbing.

**Phase 5 — validation + docs.** On-device run, then update [04-engine-api.md](./04-engine-api.md),
[02-router.md](./02-router.md), [05-native-build.md](./05-native-build.md) §1, and the projector/pairing
matrix.

## 5. Risks & open questions

- **Unmerged upstream.** PR #509 is open; no release, no CI. Expect a rebase burden when it merges (or if
  it changes shape) — same maintenance model as the existing three patches.
- **MTP dependency.** The card's usage pairs looping with `--spec-type draft-mtp` on an `-mtp` base. Our
  app has **no MTP** path, so the reported tok/s and think-token gains may not fully carry over. Must
  quantify the benefit *without* MTP in Phase 0; a loop without MTP may not be worth shipping.
- **On-device budget.** 27B even at ~1.76-bit is several GB of weights, plus the 169 MB sidecar, plus `T=2`
  compute on an Adreno 644. Memory/perf may force a **smaller** looped base or CPU-only. Treat the 27B as
  the reference, not the only target.
- **Patch interaction.** Four patches now touch shared files (`llama-arch.*`, `llama-model.cpp`,
  `llama-graph.*`, `common/arg.cpp`); apply order must be re-verified.
- **Parser/estimator.** Sidecar metadata is non-standard; confirm `core:gguf` and `MemoryEstimator` handle
  it (no `expert_major_packed`/LES involvement expected).
- **Open questions to answer in Phase 0:** is `--loop-passes` a runtime cparams or load-time only? Which
  archs does the PR support (only `qwen35`?)? Does the sidecar function at all without the MTP head?
- **Licensing.** The adapter is MIT; the `Qwen3.8-27B` base license still governs the base weights.
