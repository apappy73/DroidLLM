# Fixture: prism-1bit

> **Status: CAPTURED (spike §4.D / D2).** Real file downloaded and dumped — see [`metadata.txt`](./metadata.txt).

## Expectation

A Bonsai **1-bit-density** GGUF. This fixture resolves the **`Q1_0` vs `PTQ1_0` naming question**
(spike §8.1 / §B1).

## Provenance

- Source repo: `https://huggingface.co/prism-ml/Ternary-Bonsai-2-4B-gguf`
- Revision: `50ebba61be85e5be07e8083db468ace0fc1bac43` (branch `main`, repo lastModified 2026-11-04)
- File: `Ternary-Bonsai-2-4B-PTQ1_0.gguf`
- Size: 949,549,920 bytes
- SHA-256: `56711263ec9a9ffeaa74a3a0e58dece8127cf9268404746c721113ca76994d60`
- License: Apache-2.0

## Observed

- `general.architecture`: `qwen35`
- `general.name`: `Ternary-Bonsai-2-4B`; `general.size_label`: `4B`; `general.type`: `model`
- `general.file_type`: **143**
- `qwen35.context_length`: 262144
- Observed tensor-type id(s): **F32 (0) × 225**, **PTQ1_0 (143) × 201**
- `clip.*` keys: none
- `split.*` keys: none (single-file)
- Interpretation: the Bonsai "1-bit density" file uses **id 143 (`PTQ1_0`)** — the fork's **ternary**
  group-128 format (1.75 bpw) — **not** `Q1_0` (id 41, upstream binary). The repo ships no `Q1_0` variant;
  `PTQ1_0` is what "1-bit density" means here (spike §8.1).
- Resolves (spike §8 open item): §8.1, and the §10.5 type-table row.
- Extra: the file carries a Prism-private metadata namespace `prism.hadamard.*` (tied_output, version,
  block_size, transform, weight_names, sign_widths, sign_values, …). The parser does not interpret it but
  must tolerate unknown keys.

## Files

- `metadata.txt` — produced by `gguf-py/scripts/gguf_dump.py` (spike §7); do not hand-edit.
- `*.gguf` — model file; git-ignored by default.
