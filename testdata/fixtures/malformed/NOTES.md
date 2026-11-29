# Fixture: malformed

> **Status: TBD-by-spike** — placeholder. Populate per [../README.md](../README.md).

## Expectation

Tiny **synthetic** files (hand-made, a few bytes each) that exercise the parser's robustness rules
([parser §7](../../../docs/01-gguf-parser.md)). Unlike the other folders, these `.gguf` files **are
committed** (see [../../.gitignore](../../.gitignore)).

## Planned files

| File | Case | Expected |
|---|---|---|
| `bad-magic.gguf` | wrong magic | `ParseError.BadMagic` |
| `truncated-kv.gguf` | KV cut off mid-value | `ParseError.Truncated` |
| `huge-counts.gguf` | `tensor_count`/`kv_count` implausible | `ParseError.LimitExceeded` |
| `bad-version.gguf` | unsupported GGUF version | `ParseError.UnsupportedVersion` |
| `huge-dim.gguf` | `n_dims` > 4 | `ParseError.BadDimensions` |

## Observed (fill during spike §4.D)

- Confirmed: no OOM, no crash, clean `ParseError` for each case —
- Resolves (spike §8 open item): parser §7 robustness

## Files

- `*.gguf` — tiny synthetic inputs (committed).
