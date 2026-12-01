# 07 — Phase 0 Spike Plan

**Status:** draft for review · **Blocks:** [01-gguf-parser.md](./01-gguf-parser.md) fixtures, engine
routing design ([02-router.md](./02-router.md)) · **Part of:** [../PRJ-DEFINITION.md §6](../PRJ-DEFINITION.md)

## 0. Why this comes first

The GGUF parser spec is **low-risk but downstream** — it consumes facts the spike produces. The spike
is **high-risk and blocking**: if the PrismML fork does not cross-compile for Android, or cannot run
`PQ2_0`/`Q2_0` at usable speed, the whole engine-routing design changes *before* parser fixtures are
worth writing. Do the spike first to preserve optionality; open the parser schema draft as a
parallel-track stub only after this plan is agreed.

---

## 1. Objective & exit criteria

**Objective:** produce a **go/no-go decision on the PrismML engine path** and a baseline
performance/memory profile on a physical Android 15 device.

**Exit criteria (decision rules):**

| Decision | GO if | NO-GO / re-plan if |
|---|---|---|
| **Fork compiles for Android** | cross-compiles for `arm64-v8a` with only minor patches; all `.so` pass 16 KB alignment | needs deep, non-upstreamable changes, or alignment fails |
| **Prism text runtime** | a `PQ2_0` and a `Q2_0` model load and decode at *usable* speed (threshold set in §6) | loads but decode is unusable, or crashes |
| **Prism vision in v1** | a vision LM + projector pair loads, describes an image correctly, and projector RSS fits an 8 GB device | projector RSS too high, or only works on 12 GB+ |
| **Graceful failure** | an unsupported projector type fails with a caught error, no crash | native crash hard-kills the process |
| **ModelScope as a peer source** | file list returns SHA-256 + sizes; a resumable download works | list lacks hashes and no alt hash source exists |

**Deliverable:** a one-page go/no-go memo (§10 template) with the exact pinned commit that builds, the
measured tokens/sec and peak RSS, the Prism-vision decision, and the captured fixture files.

## 2. Scope / non-goals

- **In scope:** one device-first cross-compile; text + vision smoke runs; measurement; fixture capture;
  endpoint verification.
- **Out of scope:** the Compose UI, the source layer beyond an endpoint check, the Room store, and any
  optimization (GPU offload, KV quantization).

---

## 3. Build configuration

| Item | Value |
|---|---|
| Repo | `https://github.com/PrismML-Eng/llama.cpp` |
| Branch/tag | pinned release **`prism-b12220-41c86f7`** (commit `41c86f7`; full SHA via `git ls-remote --tags`) — supersedes `prism-b12128-d7b2896` (`d7b2896`); **not** `prism-v6` |
| NDK | r28+ |
| Target | `arm64-v8a`, `android-35` |
| Flags | `-DLLAMA_BUILD_MTMD=ON`, `-DLLAMA_BUILD_TOOLS=OFF`, `-DBUILD_SHARED_LIBS=ON` |

> ⚠️ **Verify before building:** (a) the tag `prism-b12220-41c86f7` exists in the fork's releases — the
> fork's own docs referenced branch `prism` / dev line `prism-v7`; (b) the exact mtmd option name (it
> has appeared as `LLAMA_BUILD_MTMD` but mtmd lives under `tools/mtmd/` and may be gated differently at
> this commit). Record the resolved values in the memo.

> **Pin bump (Nov 2026).** The pin has advanced to **`prism-b12220-41c86f7`** (Nov 24, 2026). The §11
> executed results below were captured at `prism-b12128-d7b2896` and stand as the baseline; the new pin
> adds the **Arm-CPU NEON repack for `PQ2_0`** and a faster penalty-sampling path, so §11.6 numbers should
> be re-measured. `prism-b12232-f702476` (Nov 26) is CUDA-only — not the pin.

---

## 4. Tasks & acceptance criteria

### A. Build validation
| # | Task | Method | Acceptance criteria |
|---|---|---|---|
| A1 | Check out the pinned release | `git checkout prism-b12220-41c86f7` | exact commit recorded; matches the memo |
| A2 | Cross-compile `arm64-v8a` (NDK r28+) with the §3 flags | CMake + `android.toolchain.cmake` | build completes; `.so` set produced (`libllama`, `libggml*`, `libmtmd`) |
| A3 | 16 KB LOAD alignment | `llvm-readelf -l <lib.so> \| grep LOAD` | every `.so` reports `0x4000` (16384) alignment |
| A4 | Patch inventory | diff against upstream | list every manual patch; classify each as minor/local vs. deep |

### B. Text-only PrismML runtime
| # | Task | Method | Acceptance criteria |
|---|---|---|---|
| B1 | Load a Bonsai **1-bit-density** GGUF (upstream-compatible) via the JNI surface | adb + a minimal harness | generates coherent text |
| B2 | Load a **`Q2_0` Ternary** GGUF (fork-required) | same | generates coherent text |
| B3 | Measure TTFT, tokens/sec, peak RSS | §6 instrumentation | numbers recorded per model |
| B4 | mmap residency | compare peak RSS to file size | RSS < file size confirmed (or explain why not) |
| B5 | Router discrimination | parse GGUF tensor types in the harness | correctly separates the 1-bit (standard) file from the `Q2_0` (Prism) file |

> **Naming discrepancy to resolve (B1):** earlier sources describe Bonsai's 1-bit-density format as
> `PTQ1_0` (dense trits) and treat `Q1_0` as an **unrelated** upstream ggml type; the task list calls it
> "`Q1_0` Bonsai GGUF". The spike must settle this from real files — capture the actual tensor-type id
> **and** `general.name`/quant key for the file used, and record which name is correct. This directly
> determines the parser's type table ([01-gguf-parser.md §3.2](./01-gguf-parser.md)).

### C. Vision (mtmd) runtime
| # | Task | Method | Acceptance criteria |
|---|---|---|---|
| C1 | Load a vision LM + `mmproj` pair (SmolVLM2 or small Qwen2-VL) | harness with `LLAMA_BUILD_MTMD=ON` | `libmtmd` present and linked; produces a correct image description |
| C2 | Projector identification | read `clip.projector_type` (and `clip.has_vision_encoder`) | value matches the known family |
| C3 | Incremental projector RSS | measure with/without projector loaded | delta recorded; projector unloadable **independently** of the LM |
| C4 | Graceful failure | load an unsupported projector type | returns a caught error; **no crash**; process survives |

### D. Fixture capture (for the parser)
| # | Task | Acceptance criteria |
|---|---|---|
| D1 | Save a standard `Q4_K_M` text GGUF | included in the fixture set |
| D2 | Save a PrismML 1-bit GGUF (see B1 naming) | included; type id recorded |
| D3 | Save a PrismML `Q2_0` GGUF | included; type id recorded |
| D4 | Save a vision LM + matching `mmproj` pair | included |
| D5 | Dump raw GGUF metadata KV + tensor table for each | one text dump per file, committed |

> The parser spec is written **against these real dumps**, never against assumptions.

### E. ModelScope connectivity
| # | Task | Method | Acceptance criteria |
|---|---|---|---|
| E1 | List files for a known GGUF repo | `GET /api/v1/models/{repo}/repo/files?Revision=master&Recursive=true` | response includes file **sizes and SHA-256** |
| E2 | Determine the download URL and test resume | try the `/repo?Revision=master&FilePath={file}` pattern (and the `/resolve/master/{file}` pattern) | the correct pattern is identified; a `Range` request returns `206` with a correct `Content-Range` |

---

## 5. Device test matrix

| Role | Device (e.g.) | SoC | RAM | GPU | Android | Page size | What it tests |
|---|---|---|---|---|---|---|---|
| Primary / midrange | Pixel 8a-class | Tensor G3 / SD 7-series | 8 GB | Mali/Adreno | 15 | **16 KB** | the realistic target: Prism + vision memory fit |
| Flagship | SD 8 Gen 3-class | Snapdragon 8 Gen 3 | 12–16 GB | Adreno | 15 | 16 KB | headroom; fast-path numbers |
| Secondary / low | 6–8 GB device | mid SoC | 6–8 GB | mid GPU | 15 | 4 KB | failure-mode / throttle behavior; 4 KB regression check |

Notes: at least one device **must** be a 16 KB-page device (Android 15 requirement). If only one device
is available, use the midrange role and record the gap.

## 6. Measurements & instrumentation

| Metric | How |
|---|---|
| Time-to-first-token | wall clock from request to first token callback |
| Prefill / decode tokens/sec | total tokens ÷ elapsed, split by phase |
| Peak RSS | `adb shell dumpsys meminfo <pkg>` sampled during and after load; also `/proc/<pid>/status` VmHWM |
| mmap residency | compare VmRSS to file size (§B4) |
| Projector RSS delta | peak RSS with projector minus peak RSS without |
| 16 KB compliance | `readelf -l` (off-device) + Play pre-launch report |
| Thermal/throttle | tok/s sampled every N tokens over a long run |

**Usable-speed threshold (set in the memo):** propose *decode ≥ 4 tok/s on the midrange device for a
small Bonsai model*; below it, Prism text is a NO-GO for v1. **Measured** on the HONOR REA-NX9:
**4.03 tok/s** (`PQ2_0`) and **≈4.7 tok/s** (`Q2_0`) ⇒ above the floor.

## 7. Fixture capture procedure

1. Download each model to a workstation (not the device).
2. Run the metadata dump tool (or a short script using the parser-to-be) to emit every KV pair and every
   `tensor_info` entry with its numeric type id.
3. Store under `testdata/fixtures/<model>/` with `metadata.txt` + a `NOTES.md` recording: source repo,
   revision, file size, sha256, and the observed tensor-type ids.
4. Keep files small (prefer tiny/small quant variants) so fixtures stay in-repo.

## 8. Assumptions to verify (do not bake into the parser until confirmed)

1. **1-bit format name** — `Q1_0` vs `PTQ1_0` (§B1).
2. **Tensor-type ids** for `PQ2_0` / `PTQ1_0` at the pinned commit.
3. **mtmd CMake option** name and whether `libmtmd` is shared by default.
4. **arm64 CPU/NEON viability** of the fork's low-bit kernels (model cards mention CPU/NEON for some,
   Metal/CUDA for others — Android is CPU-first).
5. **Split metadata keys** (`split.no` / `split.count` / `split.tensors.count`).
6. **ModelScope** file-list hash field and the correct download URL pattern (§E).
7. **`clip.*` keys** (`clip.projector_type`, `clip.has_vision_encoder`, `clip.has_audio_encoder`).

## 9. Abort / re-plan triggers

- Fork fails to cross-compile without deep changes ⇒ re-evaluate the single-build strategy
  ([../PRJ-DEFINITION.md §3.2](../PRJ-DEFINITION.md)) before continuing.
- Prism decode unusable on the midrange device ⇒ defer Prism to v2; ship upstream text+vision first.
- Vision projector RSS breaks the 8 GB budget ⇒ narrow the allowlist or defer vision.
- mtmd API diverges from the design's assumptions ⇒ revisit [04-engine-api.md](./04-engine-api.md).

## 10. Deliverable memo template (one page)

```
Phase 0 Spike — Go/No-Go Memo
Date:
Device(s):

1. Pinned commit that builds successfully:
2. Build patches required (count + nature):
3. 16 KB alignment: PASS / FAIL
4. Text runtime — model / TTFT / decode tok/s / peak RSS:
5. Vision runtime — model / projector_type / projector RSS delta / unload OK?:
6. Graceful-failure test: PASS / FAIL
7. ModelScope list + resume: PASS / FAIL (notes):
8. Decision: Prism text ⇒ GO / NO-GO.  Prism vision ⇒ IN v1 / DEFERRED.
9. Fixtures captured (paths):
10. Assumptions resolved (from §8):
```

---

## 11. Spike results — executed

> Executed against the pinned fork clone at `…\Temp\droidllm-spike\llama.cpp` and a cross-compile built on
> this workstation, then run on an attached arm64 Android 15 device. All source-level items are resolved
> (11.1–11.4); the device-dependent text/vision/fixture tasks (11.5) are now executed too.

### 11.1 A. Build validation

| # | Task | Result | Detail |
|---|---|---|---|
| A1 | Pinned release checkout | **PASS** | `prism-b12128-d7b2896` = commit `d7b28968306207fd176e7ff10796ccb6be607865` (confirmed via `git ls-remote --tags`). |
| A2 | Cross-compile `arm64-v8a` | **PASS** | NDK **r28c `28.2.13676358`** + CMake `3.31.6`/Ninja. Produced **6 `.so`**: `libggml-base`, `libggml-cpu`, `libggml`, `libllama`, `libllama-common`, `libmtmd`. All `ELF64 / AArch64 / DYN`. |
| A3 | 16 KB LOAD alignment | **PASS** | Every `LOAD` segment in all 6 `.so` reports alignment **`0x4000` (16384)**. |
| A4 | Patch inventory | **DONE (source)** | **60 files / ~1,193 marker hits** touch the Prism surface (see 11.4). No manual patch was needed to build — see the one config fix below. |

**Build configuration that works** (recorded for the memo):

```
-DCMAKE_TOOLCHAIN_FILE=<ndk>/build/cmake/android.toolchain.cmake
-DANDROID_ABI=arm64-v8a  -DANDROID_PLATFORM=android-35  -DANDROID_NDK=<ndk>
-DCMAKE_BUILD_TYPE=Release  -G Ninja
-DLLAMA_BUILD_MTMD=ON  -DLLAMA_BUILD_TOOLS=OFF  -DBUILD_SHARED_LIBS=ON
# required additions for a clean headless build:
-DLLAMA_BUILD_APP=OFF        # see below
-DLLAMA_CURL=OFF  -DGGML_OPENMP=OFF  -DLLAMA_BUILD_TESTS=OFF  -DLLAMA_BUILD_EXAMPLES=OFF  -DLLAMA_BUILD_SERVER=OFF
```

**One config fix, no patch required.** With `LLAMA_BUILD_TOOLS=OFF` the default `LLAMA_BUILD_APP=ON`
(the "unified binary") fails to compile — `app/download.cpp:1: 'arg.h' file not found`, because the
unified binary links the tools-gated `*-impl` libs. Setting **`-DLLAMA_BUILD_APP=OFF`** fixes it.
Classification: **minor / local (build-config only)** — upstreamable as a CMake default, not a fork patch.

**Artifact dependency graph** (from `llvm-readelf -d`): `libggml-base` → `libggml-cpu` → `libggml` →
`libllama` → `libmtmd`, with **only** system deps (`libc`, `libm`, `libdl`). **`libmtmd` does *not*
link `libllama-common`** — the mtmd isolation assumption in §3 holds. `libllama-common.so` builds but is
not in the runtime chain mtmd needs.

**ARM feature detection at configure time:** `HAVE_DOTPROD`, `HAVE_MATMUL_INT8`, `HAVE_FP16_VECTOR_ARITHMETIC`
all reported **Failed** in the baseline cross-compile → the default build enables NEON + FMA only.
The i8mm (`__ARM_FEATURE_MATMUL_INT8`) SMMLA fast path for `PTQ1_0` and the dotprod paths are therefore
**off** unless `GGML_CPU_ALL_VARIANTS`/`-march` are used. Perf-only follow-up, not a correctness issue.

> **Resolved in `:engine:impl`.** The shipping native build turns on `GGML_CPU_ALL_VARIANTS` and picks
> the best CPU variant the device supports at runtime, so the dotprod/i8mm/fp16 kernels are used where
> the hardware has them ([05-native-build.md §5](./05-native-build.md)). The module builds all seven
> Android variants and loads the top-scoring one; a device below a variant's feature level simply
> selects a lower one (feature detection is compiled separately → no SIGILL). This is the fix for the
> §12.1 "i8mm/dotprod paths off" perf blocker — re-measured on device at **≈1.6× decode** (§11.6).

### 11.2 §8 assumptions — resolved

| # | Assumption | Resolution |
|---|---|---|
| 1 | **1-bit format name** | **RESOLVED — they are two different types, both present.** `Q1_0` (id **41**) is upstream **binary 1-bit**, group 128. `PTQ1_0` (id **143**) is Prism **ternary**, group 128, **1.75 bpw**. Distinct enum entries with distinct quantize/vec_dot kernels; the fork author's comments state this explicitly. Which one a given model uses is a **per-file fact** ⇒ still needs a fixture (D2). |
| 2 | Tensor-type ids | **RESOLVED.** `PQ2_0 = 142`, `PTQ1_0 = 143` (also `Q1_0 = 41`, `Q2_0 = 42`, plus `TQ1_0=34`, `TQ2_0=35`, `MXFP4=39`, `NVFP4=40`). Ids 43–141 unused; `GGML_TYPE_COUNT = 144`. |
| 3 | mtmd CMake option | **RESOLVED.** `option(LLAMA_BUILD_MTMD … OFF)`; guard `if (LLAMA_BUILD_MTMD AND NOT (LLAMA_BUILD_COMMON AND LLAMA_BUILD_TOOLS))`. With `TOOLS=OFF`, `LLAMA_BUILD_MTMD=ON` builds `libmtmd` standalone. `libmtmd` links `libllama`+`libggml*` only (no `llama-common`). |
| 4 | arm64 CPU/NEON viability | **RESOLVED — YES.** Real `__ARM_NEON` kernels exist for `PQ2_0`/`PTQ1_0` (`ggml-cpu/arch/arm/quants.c`) with scalar fallbacks, and are registered in the CPU type-trait table (`ggml-cpu.c`). No x86-only guard. |
| 5 | Split metadata keys | **RESOLVED.** `split.no`, `split.count`, `split.tensors.count`. |
| 6 | ModelScope hash field / URL | **RESOLVED.** See 11.3. |
| 7 | `clip.*` keys | **RESOLVED.** `clip.projector_type`, `clip.has_vision_encoder`, `clip.has_audio_encoder` (+ `clip.has_gen_audio_encoder`; mixed-modality variants `clip.vision.*` / `clip.audio.*` / `clip.gen.audio.projector_type`). Projector types are **strings**; unknown ⇒ `PROJECTOR_TYPE_UNKNOWN` ⇒ runtime error. |

**Wire geometry (from `ggml-common.h`, informative — the parser never reads tensor data):**

| type | id | block | block size | layout |
|---|---|---|---|---|
| `Q1_0` | 41 | 128 | 18 B | `{f16 d; u8 qs[16]}` binary |
| `Q2_0` | 42 | 64 | 18 B | `{f16 d; u8 qs[16]}` 2-bit |
| `PQ2_0` | 142 | 128 | 34 B | `{f16 d; u8 qs[32]}` 2-bit, group-128 |
| `PTQ1_0` | 143 | 128 | 28 B | `{u8 qs[24]; u8 qh[2]; f16 d}` ternary, group-128 |

> ⚠️ **Legacy-id hazard confirmed in source.** `gguf.cpp` explicitly detects files that use **id 42 with
> the legacy Prism group-128 packing** and refuses them with a "use the `PQ2_0` (id 142) version" error.
> This is exactly the §3.2 caution — the parser must treat id **42** as ambiguous (upstream group-64 vs
> legacy Prism group-128) and must not assume the packing from the id alone.

### 11.3 E. ModelScope connectivity

| # | Task | Result | Detail |
|---|---|---|---|
| E1 | File list w/ hashes | **PASS** | `GET /api/v1/models/{repo}` → **200** with `gguf_file_list` incl. **`sha256` + `size`**. (Note: `/api/v1/models/{repo}/repo/files` → **403** — use the model endpoint, not `…/repo/files`.) |
| E2 | Download URL + resume | **PASS** | `GET /api/v1/models/{repo}/repo?Revision=master&FilePath={file}` → **302** → signed CDN → **206 Partial Content** with `Content-Range: bytes 0-1023/<total>` and `Accept-Ranges: bytes` ⇒ **resumable**. `/models/{repo}/resolve/master/{file}` (HEAD) also → 200. |

### 11.4 A4 — Prism surface inventory (60 files)

**Core format / parser-relevant:** `ggml/include/ggml.h` (type enum), `ggml/src/ggml-common.h` (block
structs), `ggml/src/ggml.c` (type traits + ftype map), `ggml/src/gguf.cpp` (reader + legacy-Q2_0
detection), `include/llama.h` (ftype enum).
**Python/converters:** `gguf-py/gguf/constants.py`, `gguf-py/gguf/gguf_writer.py`, `conversion/base.py`.
**CPU (Android-critical):** `ggml/src/ggml-cpu/{ggml-cpu.c,quants.c,quants.h,repack.cpp,repack.h,ops.cpp,arch-fallback.h}`,
`ggml/src/ggml-cpu/arch/arm/quants.c` (**NEON**), `ggml/src/ggml-cpu/arch/x86/{quants.c,repack.cpp}`,
`ggml/src/ggml-cpu/llamafile/sgemm.cpp`.
**GPU backends (not Android-critical for v1):** CUDA, Vulkan, Metal, SYCL, OpenCL, WebGPU, Hexagon.
**Tests:** `test-ptq1_0-element-map.cpp`, `test-ptq1_0-cuda-dot.cpp`, `test-pq2-row-shapes.cpp`,
`test-quantize-fns.cpp`, `test-backend-ops.cpp`, `test-gguf.cpp`.
**CI:** `.github/workflows/release-prism.yml`.

**A4 caveat:** a real upstream-vs-fork *diff* is not meaningful here — the fork's build number `12128`
is independent of upstream's tag `b12128` (upstream b12128 is dated *after* fork HEAD). The inventory
above is the Prism surface found by direct source inspection, which is the correct method.

### 11.5 B / C / D — executed (device attached)

Text runtime (B1–B5), vision runtime (C1–C4), and fixture capture (D1–D6) were run on the attached
arm64 Android 15 device.

> The B3/C numbers below come from a **baseline `armv8-a` + NEON** build (`llama-mtmd-cli`), i.e. with
> the dotprod/i8mm fast paths **off** (§11.1). They are the "before" figure for the decode-speed work;
> the "after" figure (runtime-selected variant build) is measured in §11.6.

**Device:** HONOR REA-NX9, Android 15, arm64-v8a, **4 KB** page size.
> ⚠️ Because this device is 4 KB-page, the **16 KB runtime** requirement is *not* exercised by it — only the
> §A3 static ELF `LOAD`-alignment check covers 16 KB. A 16 KB-page device run is still owed for the §5 matrix.

**B. Text-only PrismML runtime**

| # | Task | Result | Detail |
|---|---|---|---|
| B1 | Load the 1-bit-density GGUF | **PASS** | `Ternary-Bonsai-2-4B-PTQ1_0.gguf` (tensor id **143**) loads and generates text. The repo ships **no** `Q1_0` (id 41) file — Bonsai "1-bit density" *is* ternary `PTQ1_0` (§11.2 #1, §8.1 resolved). |
| B2 | Load a `Q2_0` GGUF | **PASS** | `Ternary-Bonsai-2-4B-Q2_0.gguf` (id **42**) loads and decodes at **≈4.7 tok/s** ⇒ id 42 here is the **upstream group-64** packing, *not* the legacy Prism group-128 packing that `gguf.cpp` refuses. |
| B3 | TTFT / decode tok/s / peak RSS | **PASS** | `PQ2_0`, `-c 2048 -n 32`: decode **4.03 tok/s**, **PEAK VmHWM = 1,337,812 kB (1.28 GiB)**. |
| B4 | mmap residency | **PASS (explained)** | Peak RSS exceeds the file size by a **bounded, `-c`-scaled overhead** (context + compute buffers + libs); the weight pages are mmap/file-backed. The smaps anon/file split shows the excess is **anon** (allocations), not duplicated weights — see the B3 note below. |
| B5 | Router discrimination | **PASS** | The tensor-table histogram separates the three formats by id: `PTQ1_0 (143)` / `Q2_0 (42)` / `PQ2_0 (142)` (§11.5 D). |

> **RSS root cause (resolves the earlier 6–7 GiB "vision anomaly").** `llama-mtmd-cli`'s default **`-c 0`**
> means "use the model's training context", and this model advertises **`qwen35.context_length = 262144`** —
> so the default run allocates a quarter-million-token KV cache and balloons to **6,119,884 kB (≈5.8 GiB)**
> (`c1.log`; output was a truncated `Apple`). Pinning **`-c 2048`** drops the same run to **1.28 GiB** with
> coherent output. The balloon was the **KV/context allocation (anon)**, not the projector or the weights.

**C. Vision (mtmd) runtime**

| # | Task | Result | Detail |
|---|---|---|---|
| C1 | Load a vision LM + `mmproj` pair | **PASS** | `PQ2_0` + `Ternary-Bonsai-2-4B-mmproj-Q8_0.gguf` + `apple.jpg`, `-c 2048`: **EXIT 0**, correct description ("This image features a single, vibrant red apple…"); image encoded in ≈**80,694 ms**. Peak RSS **1,958,564 kB (1.87 GiB)**. |
| C2 | Projector identification | **PASS** | `clip.projector_type = qwen3vl_merger`; `clip.has_vision_encoder = True`; `clip.has_audio_encoder` absent (vision-only). |
| C3 | Projector RSS delta + independent unload | **PASS** | Projector delta ≈ **388 MiB** (1,734,444 kB *with* projector − 1,337,812 kB *without*). Source confirms the projector is freeable independently of the LM: `mtmd_context`'s destructor calls `clip_free(...)` and `mtmd_free(ctx)` is a plain `delete` (§11.2 #7). |
| C4 | Graceful failure (unsupported projector) | **PASS** | Built a `bogus-mmproj.gguf` by byte-patching only `clip.projector_type` in the working `mmproj` (`qwen3vl_merger` → `unknownmerger0`, same 14-byte length) and running `llama-mtmd-cli … --mmproj models/bogus-mmproj.gguf --image apple.jpg -c 2048 -n 32`. The run **exited with code 1** (a normal exit code — **not** a signal/abort) after a **caught** error, no crash: `clip_init: failed to load model '…bogus-mmproj.gguf': load_hparams: unknown projector type: unknownmerger0` → `mtmd_get_memory_usage: error: Failed to load CLIP model` → `Failed to load vision model`. Peak `VmHWM = 1,335,196 kB`. Matches the source path in §11.2 #7. |

**D. Fixture capture** — all committed under [`testdata/fixtures/`](../testdata/fixtures/) (`metadata.txt` + `NOTES.md`; `*.gguf` git-ignored):

| # | Task | Result | Fixture |
|---|---|---|---|
| D1 | Standard `Q4_K_M` text GGUF | **PASS** | `testdata/fixtures/text-q4_k_m` — Qwen2.5-0.5B-Instruct-GGUF |
| D2 | Prism 1-bit GGUF | **PASS** | `testdata/fixtures/prism-1bit` — id **143** (`PTQ1_0`) |
| D3 | Prism `Q2_0` / `PQ2_0` GGUF | **PASS** | `testdata/fixtures/prism-q2_0` (id **42**) · `prism-pq2_0` (id **142**) |
| D4 | Vision LM + matching `mmproj` | **PASS** | `testdata/fixtures/vision-qwen3vl` (LM `qwen35` + `qwen3vl_merger` projector) |
| D5 | Raw metadata + tensor dump per file | **PASS** | `metadata.txt` per folder; vision uses `metadata.lm.txt` / `metadata.mmproj.txt`; split uses `metadata.part1.txt` / `metadata.part2.txt` |
| D6 | Real 2-part split model | **PASS** | `testdata/fixtures/split-2part` — 2 parts (`…-00001-of-00002.gguf` / `…-00002-of-00002.gguf`), `split.no` 0/1, `split.count` 2, `split.tensors.count` 291; lossless (146 + 145 = 291 tensors, 0 overlap). Confirms the **metadata-in-part-0-only** convention. |

> **New parser caveat discovered (fixtures):** `general.file_type` is a **separate enum from `ggml_type`**.
> The same file can report `general.file_type = 141` while its tensors are id **142** (`PQ2_0`), and `Q2_0`
> files report ftype **41** while their tensors are id **42**. The authoritative quant signal is the
> **tensor-table type id**, never `general.file_type`. Also: Prism GGUFs carry a private
> `prism.hadamard.*` metadata namespace (tied_output, version, block_size, transform, weight_names,
> sign_widths/sign_values, …) — the parser must **tolerate unknown keys**.

### 11.6 Decode re-measurement — runtime-selected CPU variants

Re-ran the §11.5 text benchmarks on the same device with a `GGML_CPU_ALL_VARIANTS` build of the same
pinned commit, and the **same** binaries (`llama-completion`/`llama-bench`), models and flags as the
baseline. The loader selects by feature score; `llama-bench` prints the chosen module:

```
load_backend: loaded CPU backend from .../libggml-cpu-android_armv8.6_1.so
```

(`android_armv8.6_1` = armv8.6-a + dotprod + fp16 + i8mm — the highest level this device's CPU supports;
it has no SVE/SME, so the armv9 variants score 0 and are skipped.)

| Model | Test | Baseline (`armv8-a` + NEON) | Variants (auto `armv8.6_1`) | Speed-up |
|---|---|---|---|---|
| `PQ2_0` | `llama-bench` tg64, `-t 4` | — | **6.39 ± 0.21 t/s** | — |
| `PQ2_0` | `llama-completion` decode | **4.37 t/s** | **6.96 t/s** | **1.59×** |
| `PQ2_0` | `llama-completion` prompt eval | 6.17 t/s | 10.11 t/s | 1.64× |
| `Q2_0` | `llama-completion` decode (127 tok) | **3.60 t/s** | **5.65 t/s** | **1.57×** |
| `Q2_0` | `llama-completion` prompt eval | 5.63 t/s | 7.90 t/s | 1.40× |

**Conclusion.** The variant build lifts decode **≈1.6×** on this midrange device, consistent across
`PQ2_0` and `Q2_0` and on both prompt-eval and decode. This closes the §12.1 perf blocker: the earlier
4–5 tok/s figure was the `armv8-a` emulated-int8 path, not a hardware ceiling. The load-time
delta over a single baseline `.so` is ≈29 MB (`docs/05-native-build.md` §5).


---

## 12. Go/No-Go memo (filled)

```
Phase 0 Spike — Go/No-Go Memo
Date: 2026-11-28
Device(s): HONOR REA-NX9, Android 15, arm64-v8a, 4 KB page (16 KB runtime not exercised)

1. Pinned commit that builds successfully:
   d7b28968306207fd176e7ff10796ccb6be607865  (tag prism-b12128-d7b2896)
2. Build patches required (count + nature):
   0 patches. 1 required build-config flag: -DLLAMA_BUILD_APP=OFF
   (standalone default breaks under LLAMA_BUILD_TOOLS=OFF: app/'arg.h' not found).
3. 16 KB alignment: PASS (static) — all LOAD segments 0x4000 in all 6 .so.
   16 KB RUNTIME not exercised (device is 4 KB-page).
4. Text runtime — model / decode tok/s / peak RSS:
   PQ2_0 (Ternary-Bonsai-2-4B), -c 2048: 4.03 tok/s, peak 1,337,812 kB (1.28 GiB).
   Q2_0 decodes ≈4.7 tok/s. PTQ1_0 loads + generates.
   (Default -c 0 = training context 262144 → 5.8 GiB; -c 2048 fixes it — see §11.5.)
5. Vision runtime — model / projector_type / projector RSS delta / unload OK?:
   PQ2_0 + mmproj-Q8_0; clip.projector_type = qwen3vl_merger;
   projector delta ≈ 388 MiB (1.73 GiB w/ − 1.28 GiB w/o); correct image description;
   unload independent of the LM = OK (source: mtmd_context dtor frees clip contexts).
6. Graceful-failure test: PASS — unsupported projector (`clip.projector_type` patched to
   `unknownmerger0`) errors out with a caught runtime error and a clean EXIT 1, no crash
   ("unknown projector type" → "Failed to load CLIP model" → "Failed to load vision model").
7. ModelScope list + resume: PASS
   (list via /api/v1/models/{repo} → sha256+size; download 302→CDN→206 resumable;
   note /repo/files returns 403.)
8. Decision: Prism text ⇒ GO (4.03–4.7 tok/s on a midrange device).
   Prism vision ⇒ IN v1 (correct output, projector ≈388 MiB fits an 8 GB budget).
9. Fixtures captured (paths):
   testdata/fixtures/text-q4_k_m, prism-1bit, prism-q2_0, prism-pq2_0,
   vision-qwen3vl (metadata.txt / metadata.lm.txt / metadata.mmproj.txt per folder),
   split-2part (metadata.part1.txt / metadata.part2.txt; split.no 0/1, count 2, tensors 291).
10. Assumptions resolved (from §8):
    #1 resolved (Q1_0=41 binary upstream vs PTQ1_0=143 ternary Prism — distinct; Bonsai 1-bit = 143);
    #2 PQ2_0=142 / PTQ1_0=143 / Q2_0=42 confirmed per file; #3 mtmd option confirmed;
    #4 arm64 CPU/NEON viable = YES; #5 split keys confirmed + fixture captured (metadata-in-part-0-only); #7 clip keys confirmed;
    #6 ModelScope confirmed. Legacy id-42 (group-128) hazard confirmed in gguf.cpp.
    NEW: general.file_type is a SEPARATE enum from ggml_type (never use it as the quant signal);
    Prism GGUFs carry a prism.hadamard.* namespace that the parser must tolerate.
```

### 12.1 Remaining blockers → next actions

| Blocker | Unblocks | Action |
|---|---|---|
| 16 KB-page device not exercised (the attached device is 4 KB) | memo item 3 (runtime) | Run the §5 matrix on a 16 KB-page arm64 Android 15 device. |
| ~~(perf) i8mm/dotprod paths off~~ | B3 numbers | **DONE + MEASURED** — `:engine:impl` builds `GGML_CPU_ALL_VARIANTS` (all 7 Android variants) and selects the best at runtime ([05-native-build.md §5](./05-native-build.md)); re-measured on device at **≈1.6× decode** vs the `armv8-a` baseline (§11.6). |
| ~~C4 not exercised on-device~~ | graceful-failure exit criterion | **DONE** — unsupported `clip.projector_type` yields a caught error + clean EXIT 1, no crash (spike §11.5 C4). |
| ~~Split fixture not captured~~ | §10 `split.*` flip | **DONE** — 2-part split captured (`testdata/fixtures/split-2part`); §10 `split.*` flipped 🟡→✅ ([01-gguf-parser.md §10](./01-gguf-parser.md)). |
| ~~§10 flip in 01-gguf-parser~~ | parser classification impl | **DONE** — the 🟡→✅ fields confirmed by the D fixtures were flipped ([01-gguf-parser.md §10](./01-gguf-parser.md)). |
