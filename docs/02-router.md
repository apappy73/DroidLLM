# 02 — Engine Router

**Status:** draft for review · **Module:** `:core:model`, backed by `:core:gguf`

The router turns a validated `LocalModel` into an `EnginePlan`. With the single-build decision
([00-architecture.md §5](./00-architecture.md), [PRJ-DEFINITION.md §3.2](./PRJ-DEFINITION.md)),
its job is limited to **vision vs. text + capability gating + pairing validation + memory
feasibility**. It does not choose between quantization backends.

---

## 1. Inputs

- `LocalModel`: LM file(s) + parsed `GgufInfo`; optional projector file(s) + parsed `GgufInfo`.
- `DeviceProfile`: total/free RAM, `ActivityManager.memoryClass`, GPU/Vulkan availability, ABI.

> **Implemented** as `RouteRequest(model, device, lmInfo, projector, projectorInfo)`. The
> `clip.has_vision_encoder` / `clip.has_audio_encoder` flags live only in the parsed header
> ([01 §10.4](./01-gguf-parser.md)), so a projector whose header has not been parsed is refused with
> `E_PROJECTOR_UNKNOWN` rather than guessed at.

## 2. Decision tree

```
Start
 │
 ├─ projector present?
 │    no ─────────────────────────────────────────────► TEXT path
 │    yes
 │      │
 │      ├─ clip.has_audio_encoder && !has_vision_encoder?
 │      │     yes ─────────────────────────────────────► refuse: E_AUDIO_PROJECTOR
 │      │
 │      ├─ has_vision_encoder?
 │      │     no  ─────────────────────────────────────► refuse: E_PROJECTOR_UNKNOWN
 │      │     yes
 │      │        │
 │      │        ├─ projector_type ∈ allowlist?
 │      │        │     no ──────────────────────────────► refuse: E_PROJECTOR_TYPE_UNSUPPORTED
 │      │        │
 │      │        ├─ projector_type pairs with LM architecture?
 │      │        │     no ──────────────────────────────► refuse: E_PROJECTOR_ARCH_MISMATCH
 │      │        │
 │      │        └─ memory feasible (LM + proj + KV)?
 │      │              no ─────────────────────────────► refuse: E_INSUFFICIENT_MEMORY
 │      │              yes ────────────────────────────► VISION path
 │
 ├─ TEXT path  ⇒ EnginePlan(engine = TextEngine,   quant format unchecked [build capability])
 └─ VISION path ⇒ EnginePlan(engine = VisionEngine, lm = …, projector = …)
```

Additional pre-checks (both paths): `E_SPLIT_INCOMPLETE` if the split set is incomplete; `W_UNKNOWN_QUANT`
is a **warning**, not a refusal, since the shipped build may still load it.

**Declared context is a ceiling, not a target.** A model may declare a context no phone can hold (the
Bonsai `qwen35` release declares 256K, i.e. tens of gigabytes of KV cache). Before the feasibility
check, the vision path picks the largest context ≤ the declared one that fits — stepping down through
32768 → 16384 → 8192 → 4096 ([`MemoryEstimator.fittingContextLength`](../core/model/src/main/kotlin/com/droidllm/core/model/MemoryEstimator.kt))
— and carries that value on the plan. `E_INSUFFICIENT_MEMORY` is raised only when even the smallest of
those does not fit. The engine loads `plan.contextLength`, so the router stays the single place that
decides how much context a device gets.

## 3. v1 allowlist and pairing matrix

The gate is a single table lookup; widening v1 later = adding rows (no engine changes).

| `clip.projector_type` | Compatible LM `general.architecture` | v1 |
|---|---|---|
| `qwen3vl_merger` | `qwen35`, `qwen3vl` | ✅ **device-verified** (Bonsai `qwen35`, spike §11.5 C1–C3); `qwen3vl` string captured from a real Qwen3-VL file |
| `qwen2.5vl_merger` | `qwen2vl` | ✅ (strings captured from a real Qwen2.5-VL file; not yet run end-to-end) |
| `qwen2vl_merger` | `qwen2vl`, `qwen2.5vl` | ✅ (legacy row, kept for older Qwen2-VL files) |
| `gemma3` | `gemma3` | ✅ (planned; fixture `[stub]`) |
| `lfm3vl` | `lfm3` | ✅ **device-verified** (Liquid-Fusion-VL-2B LM + mmproj) |
| `deepseekocr` | `unlimited-ocr2` | ✅ **device-verified end-to-end** (Unlimited-OCR-2 LM + mmproj). CLI harness: one page = 909 prompt tokens gundam / 279 base; **app path exercised** — a picked PDF is rendered per page, scanned to text by the OCR model, and saved to a text file the user picks ([06-ux-flows.md §4](./06-ux-flows.md)) |
| `resampler` | `minicpm`, `minicpm3`, `llama` | ✅ (legacy MiniCPM-V projector; text towers are MiniCPM 2.x → `minicpm`, V-4.0 → `minicpm3`, Llama3-V 2.5 → `llama`; strings from `tools/mtmd/legacy-models/`) |
| `minicpmv4_6` | `qwen35` | ✅ native to the pin (MiniCPM-V 4.6: Qwen3.5 text tower; `conversion/minicpm.py`) |
| `minicpmv4_7` | `qwen35`, `qwen35moe` | ✅ native to the pin (MiniCPM-V 4.7; `qwen35moe` when the checkpoint ships the MoE text tower) |
| `minicpm_ocr_1_0` | `qwen35` | ✅ native to the pin (MiniCPM-OCR 1.0 shares the 4.6 stack) |
| *(any other)* | — | ❌ refused with `E_PROJECTOR_TYPE_UNSUPPORTED` |

> `qwen3vl_merger` (the PrismML Bonsai release's actual `mmproj`), `lfm3vl` (Liquid-Fusion-VL-2B
> LM + mmproj) and `deepseekocr` (Unlimited-OCR-2 LM + mmproj) are exercised end-to-end on a device —
> `deepseekocr` through the app's own PDF scan-to-text path ([06-ux-flows.md §4](./06-ux-flows.md)),
> the others through the `mtmd` CLI harness; the `qwen2.5vl_merger`/`qwen2vl` and
> `qwen3vl_merger`/`qwen3vl` strings were captured from real files but have not yet been run
> end-to-end, and `gemma3` still needs a fixture. Keep this table as the single source of truth.
>
> The family is read from `clip.projector_type`; a mixed-modality file that omits it (LFM3-VL) is
> read from `clip.vision.projector_type` / `clip.audio.projector_type` instead,
> `docs/01-gguf-parser.md` §10.4.

> **Implemented** as `ProjectorSupport` in `:core:model`. The pairing heuristic
> ([03 §6](./03-sources-and-store.md)) and the Phase 2 router both read this one map, so a family is
> never "supported" in one place and refused in another. `lfm3vl` and `deepseekocr` are only loadable
> because their architectures are ported into the pinned fork as build patches
> (`engine/impl/llamacpp-patches/`, `docs/05-native-build.md` §1).

## 4. Output

```kotlin
/** The ordered file set for one side of a plan; `paths` is in shard order for the engine. */
data class ModelFiles(val files: List<ModelFile>)

/** Non-fatal notes carried on a plan (never a refusal). */
enum class RouterWarning(val code: String) { UNKNOWN_QUANT("W_UNKNOWN_QUANT") }

sealed interface EnginePlan {
    val warnings: List<RouterWarning>          // W_UNKNOWN_QUANT etc.

    data class Text(
        val lm: ModelFiles, val contextLength: Int, val chatTemplate: String?,
        override val warnings: List<RouterWarning> = emptyList(),
    ) : EnginePlan

    data class Vision(
        val lm: ModelFiles, val projector: ModelFiles,   // may be unloaded independently
        val projectorType: String, val contextLength: Int, val chatTemplate: String?,
        override val warnings: List<RouterWarning> = emptyList(),
    ) : EnginePlan

    data class Unsupported(
        val error: RouterError, override val warnings: List<RouterWarning> = emptyList(),
    ) : EnginePlan
}
```

> **Implemented** as `ModelRouter.route(RouteRequest, tryAnyway = false)` in `:core:model`, with
> `RouterError` carrying the §5 codes and copy, and `MemoryEstimator` holding the §5-[04](./04-engine-api.md)
> constants. The router only gates **vision** on memory (per the §2 tree); a text plan's estimate is
> surfaced by the model-detail view ([04 §5](./04-engine-api.md)) and enforced at load time. Because that
> estimate is uncalibrated, `tryAnyway = true` plans the smallest context instead of returning
> `E_INSUFFICIENT_MEMORY`, backing the chat banner's **Try anyway** button
> (`docs/08-improvement-plan.md` §5 D4); capability refusals are never bypassed.

## 5. Failure catalog

Every failure is a **specific, actionable** message — never a generic OOM.

| Code | Trigger | User message (example) | Suggested action |
|---|---|---|---|
| `E_PROJECTOR_TYPE_UNSUPPORTED` | `projector_type` not in allowlist | "This projector type isn't supported yet. Try a Qwen3-VL, Qwen2-VL or Gemma3 vision model." | Suggest supported repos |
| `E_PROJECTOR_ARCH_MISMATCH` | Projector family ≠ LM family | "This projector doesn't match the language model. Download the matching `mmproj` for it." | Offer the sibling `mmproj` |
| `E_AUDIO_PROJECTOR` | Audio-only projector | "This projector is for audio input, which isn't supported." | Hide vision affordance |
| `E_PROJECTOR_UNKNOWN` | Projector present, no vision/audio flag | "Can't tell what this projector does; it may be incompatible." | Offer supported models |
| `E_MISSING_PROJECTOR` | Vision LM selected, no `mmproj` | "This vision model needs its projector file." | Offer the sibling `mmproj` |
| `E_SPLIT_INCOMPLETE` | Missing split part(s) | "This model is missing part 2 of 3." | Re-download missing parts |
| `E_INSUFFICIENT_MEMORY` | Estimate > available | "Not enough memory to load this model (~X GB needed)." | Suggest quant/vision alternatives |
| `W_UNKNOWN_QUANT` | Unknown tensor type id | "Unrecognized quantization; it may not load." | Warn, allow try |

**Runtime fallback:** if `VisionEngine` is chosen but `libmtmd` fails to create the projector context
at load time, surface `E_LOAD_FAILED_PROJECTOR` with the same actionable copy as
`E_PROJECTOR_TYPE_UNSUPPORTED` — do **not** crash and do **not** fall back to silently running the LM
as text (that would silently drop the user's image).

## 6. Test matrix

| LM | Projector | Expected plan |
|---|---|---|
| text `Q4_K_M` | — | `Text` |
| text `Q2_0` (upstream) | — | `Text` |
| `PQ2_0` text | — | `Text` |
| Qwen3.5 (`qwen35`) | `qwen3vl_merger` mmproj | `Vision` |
| Qwen2-VL | `qwen2vl_merger` mmproj | `Vision` |
| Gemma3 | `gemma3` mmproj | `Vision` |
| Qwen2-VL | Gemma3 mmproj | `Unsupported(E_PROJECTOR_ARCH_MISMATCH)` |
| any | audio-only mmproj | `Unsupported(E_AUDIO_PROJECTOR)` |
| unsupported-family projector | — | `Unsupported(E_PROJECTOR_TYPE_UNSUPPORTED)` |
| split model, 1 of 3 missing | — | `Unsupported(E_SPLIT_INCOMPLETE)` |

> **Implemented** as `ModelRouterTest` in `:core:model` (every row above, plus the
> `E_PROJECTOR_UNKNOWN` / `W_UNKNOWN_QUANT` / `E_INSUFFICIENT_MEMORY` branches).
