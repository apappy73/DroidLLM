# 03 — Model Sources & Local Store

**Status:** draft for review · **Modules:** `:data:sources`, `:data:store`

Defines how models are discovered, downloaded/imported, validated, and persisted. All three sources
feed one validated local store, so the rest of the app never knows where a model came from.

---

## 1. Source interface

```kotlin
interface ModelSource {
    suspend fun search(query: String, page: String?): ResultPage<RemoteModel>
    suspend fun listFiles(repo: RepoId, revision: String = "main"): List<RemoteFile>
    fun downloadUrl(repo: RepoId, file: RemoteFile, revision: String = "main"): String
    suspend fun resolveSha256(repo: RepoId, file: RemoteFile): String?   // if exposed
    suspend fun license(repo: RepoId): License?
}

data class RemoteFile(
    val path: String, val sizeBytes: Long,
    val sha256: String?, val isGguf: Boolean, val isProjectorCandidate: Boolean
)
```

`listFiles` is responsible for surfacing **sibling `mmproj` files** so the UI can offer pairing.

## 2. Hugging Face source

- **List**: `GET /api/models/{repo}/tree/{revision}?recursive=true`; follow the `Link` header for
  pagination; filter `.gguf`. Some repos nest `.gguf` in subfolders — `recursive=true` handles this.
- **Download**: `https://huggingface.co/{repo}/resolve/{revision}/{path}`.
- **Integrity**: use the LFS object's SHA-256 from the `X-Linked-Etag` response header where present.
- **Gated repos**: read `HF_TOKEN` from settings; surface the license/acceptance step **before**
  starting the download rather than failing mid-transfer.
- **License**: read the repo's model card metadata / `LICENSE` file for display + attribution.

## 3. ModelScope source

- **List**: `GET https://modelscope.cn/api/v1/models/{repo_id}/repo/files?Revision=master&Recursive=true`.
- **Download**: `GET https://modelscope.cn/api/v1/models/{repo_id}/repo?Revision=master&FilePath={path}`
  — the `/resolve/main/...` HF convention does **not** apply.
- **Integrity**: the file listing carries an LFS `Sha256` per file, which `resolveSha256` returns
  without an extra request; the download response also echoes it as `X-Linked-ETag`.
- Treated as a **peer** source, not a dependency: if unreachable/blocked, the UI offers the HF source
  or local import for the same model.

> **Implemented and pinned behind `ModelScopeSource`.** The scheme has changed historically, so keep
> the behavior confined to that one class and re-check against the live API when it is touched.

## 4. Local file source

- Pick file(s) via `ACTION_OPEN_DOCUMENT` (`ContentResolver`), taking **persistable** URI permission.
- **Inspect before commit**: run [01-gguf-parser.md](./01-gguf-parser.md) on the stream (header only).
  - If it's an LM: create a library entry; if a sibling `mmproj` is detected by name/`clip.*`, offer to
    attach it.
  - If it's a **projector**: prompt the user to pair it with a compatible LM.
  - If split: offer to add the remaining parts.
- Access at runtime via **fd passing** ([00-architecture.md §3](./00-architecture.md)); copy into
  app-private storage only if the URI is not reliably readable across process restarts.

## 5. Downloader

- **Resumable** via HTTP `Range`; persist `bytesDownloaded`, `etag`/`lastModified`, and the target file.
- **Verified**: compute SHA-256 while streaming; compare to the source's hash before committing.
- **Foreground service** with a progress notification; survives app backgrounding.
- **Scheduling/retry**: exponential backoff, Wi-Fi-only option, and a per-file state machine.
- **Mirror switch**: the UI can swap the source for an in-flight (not-yet-committed) model.
- **Atomic commit**: download to a temp file, verify, then atomically move into the model directory.

## 6. mmproj auto-pairing

When a vision LM is selected, `listFiles` returns sibling projector candidates. Heuristics:

1. Name affinity (`mmproj-*` ≈ LM base name).
2. Parse each candidate's `clip.projector_type` and keep those that pass the router allowlist +
   pairing matrix ([02-router.md §3](./02-router.md)).
3. If exactly one candidate matches, preselect it; if several, show a picker; if none, show
   `E_MISSING_PROJECTOR` guidance.

> **Implemented.** The selection heuristic is `ProjectorPairing.select`, and
> [02-router.md §3](./02-router.md)'s matrix lives beside it as `ProjectorSupport`. It is fed from
> both directions: the **remote** side shortlists a listing's `mmproj` siblings with
> `selectRemoteProjector` / `List<RemoteFile>.projectorCandidates()` (name affinity — nothing is
> parsed yet), and the **local** side picks from the library's own projector rows with
> `LocalModelRepository.selectProjectorFor`, whose parsed `clip.projector_type` makes heuristic 2
> authoritative. A candidate that is still only *listed* falls back to heuristic 1 (name affinity).

## 7. Local store (Room)

```
models              files                         download_jobs
------              -----                         -------------
id (PK)             id (PK)                       id (PK)
displayName         modelId (FK → models.id)      modelId (FK)
sourceType          role: MAIN|SPLIT_PART|PROJ    fileId  (FK → files.id)
repoId              orderIndex   (split order)     sourceUrl
revision            fileName                       bytesDownloaded
architecture        localPath                      totalBytes
contextLength       sizeBytes                      etag
chatTemplate        sha256                         status
hasVision           typeIdsJson  (histogram)       error
prismFormats                                      updatedAt
projectorType
projectorModelId (FK → models.id, nullable)
sizeBytes           -- derived: sum of files
sha256              -- whole-model hash (if single file)
license
state: DISCOVERED|DOWNLOADING|DOWNLOADED|IMPORTED|READY|ERROR
createdAt / updatedAt

conversations                       conversation_messages
-------------                       ---------------------
id (PK)                             id (PK)
title                               conversationId (FK → conversations.id, CASCADE)
modelId (nullable, not a FK)        role: USER|ASSISTANT
systemPrompt                        text
createdAt / updatedAt               createdAt
                                    [index on conversationId]

runtime_settings          -- one row (id = 1)
----------------
id (PK, always 1)
nThreads      (nullable)
contextLength (nullable)
```

Notes:
- A **projector is itself a `models` row** (imported/parsed the same way) linked via
  `projectorModelId`; this lets the UI manage it independently and lets the engine unload it first
  under memory pressure.
- `files.role` + `orderIndex` encode split membership; `state = READY` only when the split set is
  complete.
- `typeIdsJson` keeps the raw histogram so the UI can label quants (`Q4_K_M`, `Q2_0`, `PQ2_0`, …)
  without re-parsing.
- **Chat history** is separate from the library: `conversations` holds one saved chat and
  `conversation_messages` its ordered turns (deleting a conversation cascades to its messages). A
  conversation records the model it used (`modelId`) and its `systemPrompt` but **no model foreign
  key** — a chat survives the model being deleted. `updatedAt` is bumped on every append so the
  drawer can list chats most-recently-active first. The shared `MessageRole` enum
  (`:core:model`) is stored by name. `ChatHistoryRepository` wraps the DAO and owns these
  bookkeeping rules, mirroring `LocalModelRepository`.
- **Schema versions**: the database is at **v3**. `MIGRATION_1_2` adds `conversations` and
  `conversation_messages`; `MIGRATION_2_3` adds the single-row `runtime_settings`. All are new and
  empty, so the migrations only create schema.
- **Runtime settings** holds one row (`id = 1`, `@Upsert`): the load-time knobs the runtime screen
  edits (`docs/06-ux-flows.md` §4). A `null` column means "engine default", so an empty table reads
  back as `RuntimeSettings()`; `RuntimeSettingsRepository` applies that fallback.

## 8. Licensing / attribution

- Store and display the model license; block download of license-gated repos until accepted.
- Keep an attribution view (repo, author, license) reachable from the model detail screen.

## 9. State machine

```
DISCOVERED → DOWNLOADING → DOWNLOADED → IMPORTED → READY
      └──────────────────────────────────────────────► ERROR (with reason)
```

`IMPORTED` = parsed + validated (+ paired). `READY` = all split parts present and hashes verified.

Enforced by `LocalModelRepository` (`:data:store`): `updateState` moves a model along the chain, and
`markReadyIfComplete(modelId, expectedParts)` promotes to `READY` once every part `0 until
expectedParts` is present. `expectedParts` is `split.count`, which the store does **not** persist, so
the importer passes it from the `GgufInfo` it just parsed; hash verification is likewise the caller's
precondition (the store checks presence only).
