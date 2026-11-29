# testdata — GGUF fixture corpus

Fixture corpus for the GGUF parser ([docs/01-gguf-parser.md](../docs/01-gguf-parser.md)) and the
Phase 0 spike ([docs/07-phase0-spike.md](../docs/07-phase0-spike.md)). The spike has **captured** the
text / Prism / vision / split fixtures below (real files dumped to `metadata.txt` + `NOTES.md`); the
remaining folders are still `TBD-by-spike` stubs.

## Layout

```
testdata/
├── README.md                 # this file
├── .gitignore                # keeps .gguf weights out of git (see below)
└── fixtures/
    ├── _TEMPLATE/            # copy this to create a new fixture folder
    │   ├── NOTES.md
    │   └── metadata.txt
    ├── text-q4_k_m/          # D1 — standard text model                    [captured]
    ├── prism-1bit/           # D2 — Bonsai 1-bit density (id 143 PTQ1_0)   [captured]
    ├── prism-q2_0/           # D3 — Bonsai Q2_0 (id 42)                    [captured]
    ├── prism-pq2_0/          #      Bonsai PQ2_0 (id 142, fork-only)       [captured]
    ├── vision-qwen3vl/       # D4 — vision LM + qwen3vl_merger mmproj      [captured]
    ├── vision-qwen2vl/       # D4 — vision LM + qwen2vl_merger mmproj      [stub]
    ├── vision-gemma3/        # D4 — vision LM + gemma3 mmproj              [stub]
    ├── split-2part/          #      real 2-part split model                [captured]
    └── malformed/            #      tiny synthetic bad files (committed)   [stub]
```

Each fixture folder holds:

- `NOTES.md` — provenance + observed facts (copied from `_TEMPLATE/`).
- `metadata.txt` — the raw GGUF metadata/tensor dump, produced by the dump tool during the spike.
- the model file(s) — `*.gguf` (git-ignored by default; see [.gitignore](./.gitignore)).

## Fixture → consumer map

| Folder | Fixture | Proves / resolves | Consumed by | Status |
|---|---|---|---|---|
| `text-q4_k_m` | Standard `Q4_K_M` text GGUF | architecture/context/chat-template + a mixed type histogram | spike §D1; parser §9 | **captured** |
| `prism-1bit` | Bonsai 1-bit-density GGUF | **`Q1_0` vs `PTQ1_0`** → resolves to id **143** (`PTQ1_0`) | spike §D2; parser §10.5 | **captured** |
| `prism-q2_0` | Bonsai `Q2_0` GGUF | id **42** = upstream group-64 at the pinned commit | spike §D3; parser §10.5 | **captured** |
| `prism-pq2_0` | Bonsai `PQ2_0` GGUF | fork-only id **142**; `file_type` ≠ type id | spike §D3; parser §10.5 | **captured** |
| `vision-qwen3vl` | Qwen3.5 LM + `qwen3vl_merger` mmproj | `clip.*` keys; projector identified as `qwen3vl_merger` | spike §D4/§C; router §3 | **captured** |
| `vision-qwen2vl` | Qwen2-VL LM + `qwen2vl_merger` mmproj | `clip.*` keys; router allowlist family 1 | spike §D4/§C; router §3 | stub |
| `vision-gemma3` | Gemma3 LM + `gemma3` mmproj | `clip.*` keys; router allowlist family 2 | spike §D4/§C; router §3 | stub |
| `split-2part` | Real 2-part split model | `split.*` keys + part-0-metadata convention + grouping logic | parser §5; sources §5 | **captured** |
| `malformed` | Tiny synthetic bad files | clean `ParseError`s, never OOM/crash | parser §7/§9 | stub |

## How to populate (spike §7)

1. Download each model to a **workstation**, not the device. Prefer the smallest quant variant.
2. Run the metadata dump tool to emit every KV pair and every `tensor_info` entry (with numeric type
   id) into `<folder>/metadata.txt`.
3. Fill `<folder>/NOTES.md` — provenance (repo, revision, size, sha256) and observed facts.
4. Leave `*.gguf` un-committed by default (see below). Only the `malformed/` synthetics are committed.

## Size & licensing policy

- Keep fixtures **small** (tiny/small quant variants) so the corpus stays in-repo where possible.
- Respect each model's license; record the license in `NOTES.md`.
- Do not commit large weights; rely on `.gitignore` and a documented re-download step instead.

See [.gitignore](./.gitignore) for the exact ignore rules.
