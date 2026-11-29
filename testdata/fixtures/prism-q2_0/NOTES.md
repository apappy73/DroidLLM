# Fixture: prism-q2_0

> **Status: CAPTURED (spike §4.D / D3).** Real file downloaded and dumped — see [`metadata.txt`](./metadata.txt).

## Expectation

A Bonsai **`Q2_0`** GGUF (runs on stock upstream from release b11556). Confirms the id-42 semantics at
the **pinned fork commit**, and that the parser classifies it distinctly from `PQ2_0`/`PTQ1_0`.

## Provenance

- Source repo: `https://huggingface.co/prism-ml/Ternary-Bonsai-2-4B-gguf`
- Revision: `50ebba61be85e5be07e8083db468ace0fc1bac43` (branch `main`)
- File: `Ternary-Bonsai-2-4B-Q2_0.gguf`
- Size: 1,212,103,520 bytes
- SHA-256: `64a5183b44921bdb5ac4a6f5f92007821d6ebe5c66997d3c147fd214ab9433d4`
- License: Apache-2.0

## Observed

- `general.architecture`: `qwen35`
- `general.file_type`: **41**
- Observed tensor-type id(s): **F32 (0) × 225**, **Q2_0 (42) × 201**
- `split.*` keys: none (single-file)
- Interpretation: confirm id 42 (`Q2_0`) at the pinned commit — it is the **upstream group-64** packing.
  The fork loaded and decoded this file on-device successfully (≈4.7 tok/s), i.e. it is **not** the legacy
  Prism group-128 packing, which `gguf.cpp` refuses at load. The legacy packing is a separate, older artifact.
- Resolves (spike §8 open item): §8.2, and the §10.5 type-table row.

## Files

- `metadata.txt` — produced by `gguf-py/scripts/gguf_dump.py` (spike §7); do not hand-edit.
- `*.gguf` — model file; git-ignored by default.
