# Fixture: text-q4_k_m

> **Status: CAPTURED (spike §4.D / D1).** Real file downloaded and dumped — see [`metadata.txt`](./metadata.txt).

## Expectation

A standard text GGUF using a common k-quant (`Q4_K_M`). Proves the parser reads
`general.architecture`, `<arch>.context_length`, and `tokenizer.chat_template`, and produces a normal
(mixed but interpreted) type histogram. Baseline for "ordinary model" behavior.

## Provenance

- Source repo: `https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF`
- Revision: `9217f5db79a29953eb74d5343926648285ec7e67` (branch `main`)
- File: `qwen2.5-0.5b-instruct-q4_k_m.gguf`
- Size: 491,400,032 bytes
- SHA-256: `74a4da8c9fdbcd15bd1f6d01d621410d31c6fc00986f5eb687824e7b93d7a9db`
- License: Apache-2.0

## Observed

- `general.architecture`: `qwen2`
- `general.name`: `qwen2.5-0.5b-instruct`; `general.size_label`: `630M`; `general.type`: `model`
- `<arch>.context_length`: **present** — `qwen2.context_length = 32768`
- `general.file_type`: **15** (`LLAMA_FTYPE_MOSTLY_Q4_K_M`)
- `tokenizer.chat_template`: present (Qwen ChatML template)
- `tokenizer.ggml.model`: `gpt2`; `tokenizer.ggml.pre`: `qwen2`
- Observed tensor-type id(s): **Q5_0 (6) × 133**, **F32 (0) × 121**, **Q8_0 (8) × 13**,
  **Q4_K (12) × 12**, **Q6_K (14) × 12** — 291 tensors total
- `clip.*` keys: none; `split.*` keys: none (single-file)
- Interpretation: an ordinary mixed k-quant. Several type ids coexist (F32 norms/biases, Q5_0/Q8_0/Q4_K/Q6_K
  weights), so the parser must expose the **full histogram**, not a single "the quant". `general.file_type`
  (=15) names the pipeline, not any single tensor type.
- Resolves (spike §8 open item): §8.7 — `<arch>.context_length` is present and populated at the exact key
  `{arch}.context_length` (`qwen2.` here, `qwen35.` in the Bonsai files). The **fallback chain** (what to do
  when the key is absent) remains untested — no captured file lacks it.

## Files

- `metadata.txt` — produced by `gguf-py/scripts/gguf_dump.py` (spike §7); do not hand-edit.
- `*.gguf` — model file; git-ignored by default.
