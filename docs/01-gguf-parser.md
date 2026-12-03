# 01 — GGUF Metadata Parser

**Status:** draft for review · **Module:** `:core:gguf` (pure Kotlin/JVM)

The parser reads a GGUF file's **header, metadata, and tensor table only** — never the tensor data —
and answers the questions the router needs:

1. What is the model architecture?
2. Which quantization / tensor types does it use?
3. Is it part of a split (sharded) model?
4. Is it a projector, and does it accept **images**?
5. What is its context length and chat template?

It is the foundation of automatic routing and must be built and unit-tested **before** the chat UI.

---

## 1. Non-goals

- Dequantizing or loading weights.
- Tokenizing text.
- Reading tensor *data* (only the tensor *table* is read).

## 2. GGUF format recap (v3, little-endian)

```
magic            u32   0x46554747 ("GGUF")
version          u32   (2 or 3; reject others)
tensor_count     u64
metadata_kv_count u64
metadata_kv[]    : { key: string, value_type: u32, value }
tensor_info[]    : { name: string, n_dims: u32, ne: u64[n_dims], type: u32, offset: u64 }
<pad to general.alignment, default 32>
tensor_data...
```

- **string** = `u64 length` + `length` bytes (UTF-8).
- **value_type** enum: 0 `U8`, 1 `I8`, 2 `U16`, 3 `I16`, 4 `U32`, 5 `I32`, 6 `F32`, 7 `BOOL`,
  8 `STRING`, 9 `ARRAY`, 10 `U64`, 11 `I64`, 12 `F64`.
- **ARRAY** = `value_type u32` + `count u64` + `count` values of that type.

The parser reads exactly this prefix and stops before tensor data. Both counts are attacker-controlled
input — see [§7](#7-robustness-untrusted-input).

## 3. Fields extracted

### 3.1 From metadata KV

| Key | Use |
|---|---|
| `general.architecture` | `architecture`; `"clip"` ⇒ projector file |
| `general.name` | display name |
| `general.alignment` | padding before tensor data (default 32) |
| `<arch>.context_length` | `contextLength` (arch-prefixed, e.g. `llama.`, `qwen2vl.`, `gemma3.`) |
| `<arch>.block_count` | informational (layer count) |
| `tokenizer.chat_template` | `chatTemplate` — required for correct prompting |
| `split.no`, `split.count`, `split.tensors.count` | split membership (see §5) |
| `clip.projector_type` (or `clip.vision.projector_type` / `clip.audio.projector_type`) | projector family; drives the **allowlist gate** |
| `clip.has_vision_encoder` | **authoritative vision flag** (bool) |
| `clip.has_audio_encoder` | audio-only projector detection (bool) |

> Prefer `clip.has_vision_encoder` as the primary "this projector does images" signal. Use
> `clip.projector_type` for the *family* allowlist. A mixed-modality file omits the legacy key and
> carries the family under `clip.vision.projector_type` / `clip.audio.projector_type` instead (e.g.
> LFM3-VL); the parser reads legacy, then vision, then audio. Do not infer vision from projector presence alone.
> *(Confirm exact key names against the pinned commit — see [§8](#8-open-items-verify-against-the-pinned-commit).)*

### 3.2 From the tensor table

For each `tensor_info` entry, record the ggml **type id** and accumulate a histogram. This yields
`quantizationTypes`. Typical single-type models report one dominant quant; mixed models report several.

**ggml_type id table** (partial — regenerate the full table from the pinned commit's `ggml.h`):

| id | type | notes |
|---|---|---|
| 0 | F32 | |
| 1 | F16 | |
| 2 | Q4_0 | |
| 3 | Q4_1 | |
| 6 | Q5_0 | |
| 7 | Q5_1 | |
| 8 | Q8_0 | |
| 10–15 | Q2_K … Q8_K | k-quants |
| 16–23, 29 | IQ2_XXS … IQ4_XS, IQ1_M | i-quants |
| 24–28, 30 | I8, I16, I32, I64, F64, BF16 | non-quant types |
| 34, 35 | TQ1_0, TQ2_0 | upstream ternary |
| 39, 40 | MXFP4, NVFP4 | upstream |
| 41 | **Q1_0** | upstream — **binary** 1-bit, group 128 |
| 42 | **Q2_0** | upstream from **b11556**, group 64; **ambiguous** — legacy Prism files also used id 42 with a group-128 packing. The fork's `gguf.cpp` detects this and refuses. Treat with care. |
| 142 | **PQ2_0** | **PrismML fork only** — 2-bit, group-128 (id 142 confirmed) |
| 143 | **PTQ1_0** | **PrismML fork only** — **ternary**, group-128, 1.75 bpw (id 143 confirmed) |
| ? | **pq1_0** | **PrismML fork (new pin)** — `Q1_0` **binary** at group size **64**, for tensors whose width is a multiple of 64 but not 128; `llama-quantize` falls back `q1_0`→`pq1_0` for exactly those tensors. CPU/CUDA/Metal. **`ggml_type` id to confirm at the pin** (see pin bump in [05-native-build.md](./05-native-build.md)). |

> Ids **41/42/142/143** and the wire geometry are now confirmed from the pinned fork source
> ([07-phase0-spike.md §11.2](./07-phase0-spike.md)) **and** observed per file in real fixtures (§11.5):
> `PTQ1_0` (143) used by the Bonsai 1-bit file, `Q2_0` (42), `PQ2_0` (142). `PTQ1_0` (143) is a **distinct
> type from `Q1_0` (41)**: 143 is ternary, 41 is binary — the §B1 "naming discrepancy" is resolved. Ids
> 43–141 are unused; `GGML_TYPE_COUNT = 144`.

> **⚠️ `general.file_type` is a *separate* enum from `ggml_type`** (from `include/llama.h`):
> `LLAMA_FTYPE_MOSTLY_Q8_0 = 7`, `…Q1_0 = 40`, `…Q2_0 = 41`, `…PQ2_0 = 141`, `…PQ2_0_LEGACY = 142`,
> `…PTQ1_0 = 143`. A file reported `general.file_type = 141` while its tensors are id **142** (`PQ2_0`),
> and a `Q2_0` file reported `file_type = 41` while its tensors are id **42**. **Never** derive the quant
> from `general.file_type` — the authoritative signal is the **tensor-table type id**.

> **Unknown-key tolerance.** Prism GGUFs carry a private `prism.hadamard.*` namespace (`tied_output`,
> `version`, `block_size`, `transform`, `axis`, `sign_mode`, `weight_names`, `sign_widths`, `sign_values`,
> `inverse_weight_names`, `gdn_v_grouped`). The parser must **skip unknown keys** without failing.

Derived:

- `prismFormats = quantizationTypes ∩ {PQ2_0, PTQ1_0} ≠ ∅` — **informational/compatibility only**, not
  a routing input (the shipped build is the fork; see [PRJ-DEFINITION.md §3.2](./PRJ-DEFINITION.md)).
- **Unknown type id** ⇒ do not fail the whole parse; record it and let the router warn. This is the
  forward-compatible path for new quants.
- **New low-bit types** land in newer fork pins (`pq1_0` weight type; `pq2_0m` 2-bit KV-cache type). The
  parser must treat any unlisted id as **unknown-but-tolerated** (recorded in `unknownTypeIds`), never a
  hard failure — so a pin bump does not require a parser change just to keep loading.

## 4. Projector detection

A file is a projector when **any** of:

- `general.architecture == "clip"`, or
- any `clip.*` key is present, or
- `general.type` contains `mmproj`/`projector`.

Then classify:

| Condition | Result |
|---|---|
| `clip.has_vision_encoder == true` and `clip.projector_type` ∈ allowlist | **vision-capable** |
| `clip.has_vision_encoder == true` and type ∉ allowlist | vision, but **gated out** by the router |
| `clip.has_audio_encoder == true` (no vision) | **audio-only** ⇒ must be refused (not run, not mistaken for vision) |

## 5. Split / sharded models

Detection, in order:

1. **Filename pattern** `…-NNNNN-of-MMMMM.gguf` (5-digit, e.g. `-00001-of-00003.gguf`).
2. **Metadata**: `split.count` present and `split.no` ≥ 0. `split.tensors.count` gives the total tensor
   count so the parser can verify all parts are present.

Grouping rules: parts with the same base name and the same `split.count` form one `LocalModel`; order
by `split.no`; require the full contiguous set `0..count-1` before marking the model importable.
The store keeps the ordered part list (`splitParts`).

> ⚠️ **Metadata-in-part-0-only convention (fixture-confirmed, spike §11.5 D6).** The canonical
> `llama-gguf-split` writes **all normal metadata into part 0 only**; every part gets *only* the three
> `split.*` keys (`split.no` = `0..count-1`). So a shard `n > 0` has **no** `general.architecture`,
> `<arch>.context_length`, or `tokenizer.*`. The parser must therefore read `architecture` / `name` /
> `contextLength` / `chatTemplate` / `clip.*` from **part 0** and **union the tensor tables** across all
> parts (order by `split.no`) to build the model's histogram and completeness check.

## 6. Output

```kotlin
data class GgufInfo(
    val version: Int,
    val architecture: String?,          // general.architecture
    val name: String?,                  // general.name
    val contextLength: Int?,            // <arch>.context_length
    val chatTemplate: String?,          // tokenizer.chat_template
    val quantizationTypes: Set<GgmlType>, // histogram keys
    val unknownTypeIds: Set<Int>,       // forward-compat
    val isProjector: Boolean,
    val projectorType: String?,         // clip.projector_type, else clip.vision/audio.projector_type
    val hasVisionEncoder: Boolean,      // clip.has_vision_encoder
    val hasAudioEncoder: Boolean,       // clip.has_audio_encoder
    val prismFormats: Boolean,          // PQ2_0/PTQ1_0 present (informational)
    val split: SplitInfo?               // no/count/tensorsCount
)
```

## 7. Robustness (untrusted input)

GGUF files are untrusted (`ContentResolver` imports, third-party mirrors). The parser must:

- Bound the total header size it will read (e.g. reject if the header exceeds a configurable cap).
- Reject `tensor_count` / `metadata_kv_count` / array `count` that are implausible (e.g. > 10^7) or
  exceed remaining bytes.
- Reject `n_dims` > `GGML_MAX_DIMS` (4) and non-positive dimensions.
- Never allocate based on an unvalidated length; cap string reads.
- Time-box the parse and run it before a file is committed to the library.
- Fuzz the parser with malformed headers.

## 8. Open items (verify against the pinned commit)

> **Resolved** by the Phase 0 spike — source inspection ([07-phase0-spike.md §11.2](./07-phase0-spike.md))
> plus the captured fixtures (spike §4.D / §11.5). Only the `contextLength` *fallback* chain remains
> fixture-unconfirmed.

- ~~Exact `ggml_type` ids for `PQ2_0` / `PTQ1_0`~~ ⇒ **`PQ2_0 = 142`, `PTQ1_0 = 143`** (also `Q1_0 = 41`,
  `Q2_0 = 42`, `TQ1_0 = 34`, `TQ2_0 = 35`, `MXFP4 = 39`, `NVFP4 = 40`; 43–141 unused, COUNT = 144).
  Per-file use confirmed by fixtures: 143 (Bonsai 1-bit), 42 (`Q2_0`), 142 (`PQ2_0`).
- ~~Exact split metadata key names~~ ⇒ **`split.no` / `split.count` / `split.tensors.count`** (UINT16 /
  UINT16 / INT32), confirmed by the `split-2part` fixture (spike §11.5 D6): `split.no = 0/1`,
  `split.count = 2`, `split.tensors.count = 291`. The fixture also confirms the **metadata-in-part-0-only**
  convention (see §5).
- ~~Exact `clip.*` projection keys~~ ⇒ **`clip.projector_type` / `clip.has_vision_encoder` /
  `clip.has_audio_encoder`** (+ `clip.has_gen_audio_encoder`; mixed-modality `clip.vision.*` etc.).
  Confirmed by the `vision-qwen3vl` fixture (`projector_type = qwen3vl_merger`, vision = true, audio absent).
- ~~Whether `<arch>.context_length` is always present or needs a fallback chain~~ ⇒ key name confirmed
  (`{arch}.context_length`) and **observed present and populated** in real files
  (`qwen2.context_length = 32768`, `qwen35.context_length = 262144`). The **fallback** for a file that omits
  the key is **still untested**.

## 9. Testing

- **Fixture corpus**: a text `Q4_K_M` file, a vision LM + `mmproj` pair (`qwen3vl_merger` captured;
  `qwen2vl_merger` / `gemma3` still stubs), a PrismML `Q2_0` file, a `PQ2_0` file, and a 1-bit
  (`PTQ1_0`) file — one small repo each.
- **Split fixtures**: a real 2-part model (`split-2part` captured), plus synthetic truncated / missing-part
  sets.
- **Malformed fixtures**: bad magic, truncated KV, huge counts, unknown version — expect clean
  `ParseError`s, never OOM/crash.
- JVM unit tests only; no device required.

---

## 10. Schema draft (post-spike)

> **Status:** the Phase 0 spike has landed ([07-phase0-spike.md §11](./07-phase0-spike.md)) and the fixture
> corpus exists, so most fields are now **✅ STABLE**. The few **🟡 TBD-by-spike** fields left are the ones
> whose *fixture* is still missing (the synthetic missing-part sets under `malformed/`, and the
> `contextLength` fallback chain). This section supersedes §3.2 and §6.

### 10.1 Status legend

| Mark | Meaning |
|---|---|
| ✅ | STABLE — GGUF wire format, independent of the fork; implement now |
| 🟡 | TBD-by-spike — value/key/id unconfirmed; **gate implementation** on the spike task |

### 10.2 Frozen parsing contract (✅)

```kotlin
interface GgufReader {
    /** Reads only header + metadata + tensor table. Never reads tensor data. */
    fun read(source: SeekableSource, limits: ParseLimits): GgufInfo
}

data class ParseLimits(
    val maxHeaderBytes: Long = 64L shl 20,   // bounded read
    val maxCounts: Long = 10_000_000,        // reject implausible counts
    val maxStringBytes: Int = 1 shl 20,
)
```

This interface, the bounds, and the traversal order are ✅ — they do not depend on any fork-specific
value and can be built once the spike's fixture *dumps* exist.

### 10.3 Wire types (✅)

```
enum ValueType { U8=0, I8=1, U16=2, I16=3, U32=4, I32=5, F32=6, BOOL=7, STRING=8, ARRAY=9, U64=10, I64=11, F64=12 }
string      := u64 length + bytes(UTF-8)
array       := u32 elem_type + u64 count + count × elem
tensor_info := string name + u32 n_dims + u64 ne[n_dims] + u32 ggml_type + u64 offset
```

### 10.4 Schema (annotated)

```kotlin
data class GgufInfo(
    val header: GgufHeader,                 // ✅
    val architecture: String?,              // ✅  key: general.architecture
    val name: String?,                      // ✅  key: general.name
    val contextLength: Int?,                // ✅  key: <arch>.context_length (present in all fixtures; fallback untested)
    val chatTemplate: String?,              // ✅  key: tokenizer.chat_template
    val quantization: QuantizationInfo,     // ✅ structure + id mapping
    val split: SplitInfo?,                  // ✅  keys + part-0-metadata convention fixture-confirmed (§8.5)
    val projector: ProjectorInfo?,          // ✅  clip.* keys confirmed (§8.7)
)

data class GgufHeader(                      // ✅
    val version: Int,
    val tensorCount: Long,
    val metadataKvCount: Long,
    val alignment: Int = 32,                // ✅ key: general.alignment
)

data class QuantizationInfo(
    val typeHistogram: Map<Int, Long>,      // ✅ raw ggml id → tensor count (ids are opaque ints)
    val types: Set<GgmlType>,               // ✅ id→enum mapping (§10.5)
    val unknownTypeIds: Set<Int>,           // ✅ forward-compat catch-all
    val prismFormats: Boolean,              // ✅ which ids count as Prism-only (§8.2)
)

data class SplitInfo(                       // ✅ fixture-confirmed (§8.5)
    val no: Int,                            //    key: split.no (UINT16, 0..count-1)
    val count: Int,                         //    key: split.count (UINT16)
    val tensorsCount: Int?,                 //    key: split.tensors.count (INT32; total across parts)
)

data class ProjectorInfo(
    val isProjector: Boolean,               // ✅ heuristic: general.architecture=="clip" | any clip.* key
    val projectorType: String?,             // ✅ keys: clip.projector_type, else clip.vision/audio.projector_type (§8.7)
    val hasVisionEncoder: Boolean,          // ✅ key: clip.has_vision_encoder (§8.7)
    val hasAudioEncoder: Boolean,           // ✅ key: clip.has_audio_encoder (§8.7)
)
```

### 10.5 ggml type ids (confirmed)

| id | name | Status | Note |
|---|---|---|---|
| 0,1,2,3,6,7,8 | F32,F16,Q4_0,Q4_1,Q5_0,Q5_1,Q8_0 | ✅ | |
| 10–15 | Q2_K…Q8_K | ✅ | k-quants |
| 16–23, 29 | IQ2_XXS…IQ4_XS, IQ1_M | ✅ | i-quants |
| 24–28, 30 | I8,I16,I32,I64,F64,BF16 | ✅ | non-quant |
| 34, 35 | TQ1_0, TQ2_0 | ✅ | upstream ternary |
| 39, 40 | MXFP4, NVFP4 | ✅ | upstream |
| 41 | `Q1_0` | ✅ | upstream **binary** 1-bit, group 128. Confirmed at the pinned commit; **no fixture ships one** (the Bonsai repo ships `PTQ1_0`/143 instead). |
| 42 | `Q2_0` | ✅ | upstream **group-64**; fixture-confirmed (decodes on-device). **Ambiguous**: legacy Prism files reused id 42 with group-128 — the fork's `gguf.cpp` refuses those. Classify from the id, but tolerate the legacy case. |
| 142 | `PQ2_0` | ✅ | fork-only 2-bit, group-128; fixture-confirmed (`prism-pq2_0`, file_type 141). |
| 143 | `PTQ1_0` | ✅ | fork-only **ternary** group-128, 1.75 bpw; fixture-confirmed (`prism-1bit`). |

> **Never use `general.file_type` for classification** — it is a **separate enum** from `ggml_type`
> (see §3.2). Example: the `PQ2_0` file reports `general.file_type = 141` while its tensors are id **142**.

### 10.6 Field status table

| Field | Key / source | Status | Spike ref |
|---|---|---|---|
| `version`, `tensorCount`, `metadataKvCount` | header | ✅ | — |
| `architecture` | `general.architecture` | ✅ | — |
| `name` | `general.name` | ✅ | — |
| `alignment` | `general.alignment` | ✅ | — |
| `chatTemplate` | `tokenizer.chat_template` | ✅ | — |
| `contextLength` | `<arch>.context_length` | ✅ | §8.7 (key + presence confirmed; fallback untested) |
| `quantization.typeHistogram` | tensor table | ✅ | — |
| `quantization.types` / `prismFormats` | ggml ids | ✅ | §8.2 (ids + per-file use confirmed) |
| `split.*` | `split.no` / `split.count` / `split.tensors.count` | ✅ | §8.5 + §11.5 D6 (fixture: 0/1, 2, 291; part-0-metadata convention) |
| `projector.isProjector` | `general.architecture=="clip"` / `clip.*` | ✅ (heuristic) | §8.7 |
| `projector.projectorType` | `clip.projector_type`, else `clip.vision.projector_type` / `clip.audio.projector_type` | ✅ | §8.7 (fixture: `qwen3vl_merger`; mixed-modality fallback for LFM3-VL) |
| `projector.hasVisionEncoder` | `clip.has_vision_encoder` | ✅ | §8.7 (fixture: true) |
| `projector.hasAudioEncoder` | `clip.has_audio_encoder` | ✅ | §8.7 (fixture: absent for a vision-only projector) |

### 10.7 Implementation boundary

**Can be implemented now (safe):** all of §10.4 — the `GgufReader` traversal, wire-type decoding,
bounds/limits, the raw `typeHistogram`, `unknownTypeIds`, the full `GgmlType` id map, `PTQ1_0`/`PQ2_0`
classification, `prismFormats`, `general.*` + `<arch>.context_length` extraction, all `clip.*` projector
keys, and the `split.*` grouping (keys + part-0-metadata convention fixture-confirmed, §8.5 / §11.5 D6).

**Still gated (fixture missing):** the `contextLength` **fallback** chain (no captured file omits the
key). Flips to ✅ once such a fixture exists (spike §4.D).
