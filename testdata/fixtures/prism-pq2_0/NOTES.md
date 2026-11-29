# Fixture: prism-pq2_0

> **Status: CAPTURED (spike §4.D / D3).** Real file downloaded and dumped — see [`metadata.txt`](./metadata.txt).

## Expectation

A Bonsai **`PQ2_0`** GGUF (fork-only, group-128). Confirms the fork-specific tensor-type **id 142** and
that the parser flags it as a Prism-only format (`prismFormats`).

## Provenance

- Source repo: `https://huggingface.co/prism-ml/Ternary-Bonsai-2-4B-gguf`
- Revision: `50ebba61be85e5be07e8083db468ace0fc1bac43` (branch `main`)
- File: `Ternary-Bonsai-2-4B-PQ2_0.gguf`
- Size: 1,146,465,120 bytes
- SHA-256: `d406b1e912c0d2a4c124ad10bf38a76ae662fdc4d24b176451403dc7b7f30409`
- License: Apache-2.0

## Observed

- `general.architecture`: `qwen35`
- `general.file_type`: **141**
- Observed tensor-type id(s): **F32 (0) × 225**, **PQ2_0 (142) × 201**
- Interpretation: confirm id 142 (`PQ2_0`) — the fork-only group-128 format.
- **Caution — `general.file_type` is a separate enum from `ggml_type`.** Here ftype = **141**
  (`LLAMA_FTYPE_MOSTLY_PQ2_0`), with a legacy alias **142** (`LLAMA_FTYPE_MOSTLY_PQ2_0_LEGACY`). The
  authoritative quant signal is the **tensor-table type id (142)**, never `general.file_type`.
- Resolves (spike §8 open item): §8.2, and the §10.5 type-table row.

## Files

- `metadata.txt` — produced by `gguf-py/scripts/gguf_dump.py` (spike §7); do not hand-edit.
- `*.gguf` — model file; git-ignored by default.
