# Fixture: vision-qwen3vl

> **Status: CAPTURED (spike §4.D / D4).** Real LM + `mmproj` pair downloaded and dumped — see
> [`metadata.lm.txt`](./metadata.lm.txt) and [`metadata.mmproj.txt`](./metadata.mmproj.txt).

## Expectation

A vision LM paired with its **`qwen3vl_merger`** `mmproj`. Confirms the `clip.*` keys the router depends
on, and that the parser reads the LM dump and the projector dump separately (two distinct files).

> **Note:** the scaffold planned `qwen2vl_merger` / `gemma3` families. The actual vision pair shipped by
> the PrismML Bonsai release is **`qwen3vl_merger`** — captured here; the `vision-qwen2vl` / `vision-gemma3`
> folders remain `TBD-by-spike`.

## Provenance

- Source repo: `https://huggingface.co/prism-ml/Ternary-Bonsai-2-4B-gguf`
- Revision: `50ebba61be85e5be07e8083db468ace0fc1bac43` (branch `main`)
- LM file: `Ternary-Bonsai-2-4B-PQ2_0.gguf` — 1,146,465,120 bytes —
  sha256 `d406b1e912c0d2a4c124ad10bf38a76ae662fdc4d24b176451403dc7b7f30409`
  (byte-identical to the `prism-pq2_0` fixture; reused here as the vision LM)
- Projector file: `Ternary-Bonsai-2-4B-mmproj-Q8_0.gguf` — 366,894,624 bytes —
  sha256 `db939d5f9b7014137810205e91d05e5f54afd72b0b3af9d33bd7d82f7906a55d`
- License: Apache-2.0 (mmproj `general.license = 'apache-2.0'`; base model `Qwen/Qwen3.5-4B-Base`)

## Observed

- LM `general.architecture`: **`qwen35`** (hybrid SSM+attention; carries `qwen35.ssm.*` keys)
- LM `general.file_type`: **141**; `<arch>.context_length`: `qwen35.context_length = 262144`
- LM tensor-type id(s): **F32 (0) × 225**, **PQ2_0 (142) × 201** (426 tensors)
- mmproj `general.architecture`: **`clip`**; `general.type`: **`mmproj`**; `general.size_label`: `334M`
- mmproj tensor-type id(s): **F32 (0) × 200**, **Q8_0 (8) × 98** (298 tensors)
- `clip.projector_type`: **`qwen3vl_merger`**
- `clip.has_vision_encoder`: **True**; `clip.has_audio_encoder`: **absent** (vision-only projector)
- `clip.vision.*`: `projection_dim=2560`, `image_size=768`, `patch_size=16`, `embedding_length=1024`,
  `feed_forward_length=4096`, `block_count=24`, `attention.head_count=16`, `image_mean=[0.5,0.5,0.5]`,
  `image_std=[0.5,0.5,0.5]`, `spatial_merge_size=2`, `is_deepstack_layers[24]`
- Interpretation: the **projector** is a standalone file (`general.architecture == "clip"`,
  `general.type == "mmproj"`) with its own tensor table — the parser must classify it via the §4 heuristic
  (clip architecture / `clip.*` keys) and read the vision flag from `clip.has_vision_encoder`.
- Resolves (spike §8 open item): §8.7 (`clip.*` keys) — key names confirmed and populated.

## Files

- `metadata.lm.txt` — LM dump (produced by `gguf-py/scripts/gguf_dump.py`, spike §7); do not hand-edit.
- `metadata.mmproj.txt` — projector dump; do not hand-edit.
- `*.gguf` — LM + `mmproj`; git-ignored by default.
