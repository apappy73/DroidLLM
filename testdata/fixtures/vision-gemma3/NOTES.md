# Fixture: vision-gemma3

> **Status: TBD-by-spike** — placeholder. Populate per [../README.md](../README.md).

## Expectation

A Gemma 3 LM paired with its **`gemma3`** `mmproj`. Second router-allowlist vision family; confirms the
`clip.*` keys generalize across families (not just Qwen). Router allowlist family 2.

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

- `metadata.lm.txt` — LM dump.
- `metadata.mmproj.txt` — projector dump.
- `*.gguf` — LM + `mmproj`; git-ignored by default.
