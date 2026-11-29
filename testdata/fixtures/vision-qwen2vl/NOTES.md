# Fixture: vision-qwen2vl

> **Status: TBD-by-spike** — placeholder. Populate per [../README.md](../README.md).

## Expectation

A Qwen2-VL LM paired with its **`qwen2vl_merger`** `mmproj`. Confirms the `clip.*` keys the router
depends on, and that the parser separates the LM dump from the projector dump. Router allowlist family 1.

## Provenance (fill during spike §4.D)

- LM repo / revision / size / sha256:
- mmproj file / size / sha256:
- License:

## Observed (fill during spike §4.D)

- LM `general.architecture`:
- mmproj `general.architecture`:
- `clip.projector_type`:
- `clip.has_vision_encoder` / `clip.has_audio_encoder`:
- Resolves (spike §8 open item): §8.7 (`clip.*` keys)

## Files

- `metadata.lm.txt` — LM dump (rename from the general dump if both are captured).
- `metadata.mmproj.txt` — projector dump.
- `*.gguf` — LM + `mmproj`; git-ignored by default.
