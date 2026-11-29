# Fixture: split-2part

> **Status: CAPTURED (spike §4.D / D5).** Real 2-part split model generated and dumped — see
> [`metadata.part1.txt`](./metadata.part1.txt) and [`metadata.part2.txt`](./metadata.part2.txt).

## Expectation

A real **2-part split** model (`…-00001-of-00002.gguf`, `…-00002-of-00002.gguf`). Confirms the exact
`split.*` metadata keys, the filename pattern, and the **metadata-in-part-0-only** convention, and
validates the grouping/completeness logic in [parser §5](../../../docs/01-gguf-parser.md).

## Provenance

- Source repo: **self-generated** — locally re-split from the `text-q4_k_m` fixture with the canonical
  `gguf-py` writer (`GGUFWriter(..., split_max_tensors=N)`), matching the C++ `llama-gguf-split` output.
- Base model: `qwen2.5-0.5b-instruct-q4_k_m.gguf` (see [`../text-q4_k_m/NOTES.md`](../text-q4_k_m/NOTES.md))
  — `https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF`, revision `9217f5db79a29953eb74d5343926648285ec7e67`.
- Files:
  - `qwen2.5-0.5b-instruct-q4_k_m-00001-of-00002.gguf` — **367,781,792 bytes** —
    sha256 `a24ace30172a7d6df599611538e34383fb35bfbef57c488fe9e7d479c89d66af`
  - `qwen2.5-0.5b-instruct-q4_k_m-00002-of-00002.gguf` — **123,618,432 bytes** —
    sha256 `b0aeb83a665988b6f76202748f8647d307972fd823d5826ac01f201d72671117`
- License: Apache-2.0 (inherited from the base model).

## Observed

- `general.architecture`: **`qwen2`** (identical to the single-file source).
- **Split metadata keys:** `split.no`, `split.count`, `split.tensors.count` — all present in **both** parts.
- Values (per part):
  | Part | `split.no` | `split.count` | `split.tensors.count` | `GGUF.tensor_count` | KVs dumped |
  |---|---|---|---|---|---|
  | `…-00001-of-00002.gguf` | **0** | **2** | **291** | 146 | 32 (29 real + 3 synthetic) |
  | `…-00002-of-00002.gguf` | **1** | **2** | **291** | 145 | 6 (3 real + 3 synthetic) |
- **Filename pattern:** `{stem}-{:05d}-of-{:05d}.gguf` — `…-00001-of-00002.gguf`.
- **Metadata-in-part-0-only convention (critical):** **part 1 (index 0) carries ALL normal metadata**
  (`general.*`, `qwen2.*`, full tokenizer, `general.file_type = 15`) **plus** the 3 `split.*` keys;
  **part 2 (index 1) carries ONLY the 3 `split.*` keys** — no `general.architecture`, no
  `<arch>.context_length`, no tokenizer. A parser must therefore read `general.*` / `<arch>.*` /
  `tokenizer.*` from **part 0** and **union the tensor tables** of every part.
- Tensor split: **146** tensors in part 1 + **145** tensors in part 2 = **291** (== `split.tensors.count`
  == the single-file source tensor count). Tensor-type ids match the source histogram (Q5_0 / F32 / Q8_0 /
  Q4_K / Q6_K).
- **Lossless verification:** 146 + 145 = 291 tensors; **0** name overlap between the two parts; the union
  of both tensor tables equals the source table (names + shapes + type ids); total tensor-data bytes
  match the source exactly (**485,452,288 B**).
- Interpretation: splitting is a **transport/packaging** concern only — the tensor *table* is partitioned
  across parts and the shared metadata lives in the first part. The parser can reconstruct a complete
  `GgufInfo` by reading metadata from part 0 and appending the tensor tables in `split.no` order.
- Resolves (spike §8 open item): **§8.5** (`split.*` key names) — key names, types, and per-part
  distribution confirmed. Same convention as the C++ `llama-gguf-split` (which sets non-split KVs only
  `if (i_split == 0)`).

## Files

- `metadata.part1.txt` — dump of **part 1** (`…-00001-of-00002.gguf`, `split.no = 0`); `metadata.txt`
  convention, one dump per part.
- `metadata.part2.txt` — dump of **part 2** (`…-00002-of-00002.gguf`, `split.no = 1`).
- `*.gguf` — the two parts; git-ignored by default (regenerate from the `text-q4_k_m` base with the
  canonical `gguf-py`/`llama-gguf-split` tool).
