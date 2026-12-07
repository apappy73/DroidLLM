# 10 — Code Review Remediation Plan

**Status:** ✅ Closed — Waves 0–3 & 5 done; Wave 4 deferred (standalone, do anytime) ·
**Related:** [08-improvement-plan.md](./08-improvement-plan.md)
(prior sequencing), [00-architecture.md](./00-architecture.md) (layers) ·
**Part of:** [PRJ-DEFINITION.md](./PRJ-DEFINITION.md)

## 0. Why this doc exists

A full read-only code review (code-review-skill workflow) surfaced a set of
latent-crash, data-integrity and UI-performance issues across `engine/impl`,
`data/store`, `core/gguf`, `feature/chat` and `app`. Nothing was modified during
the review. This doc sequences the fixes by **relevance** (impact if left) and
**dependency** (what must land before what), so they can be shipped in coherent,
reviewable batches.

Every native item assumes the pinned PrismML build
(`prism-b12220-41c86f7`, NDK r28c) — see [05-native-build.md §5](./05-native-build.md).
No change to the engine pin is part of this plan.

**Ordering logic:** stop latent crashes/data-loss first, fix foundations before
the optimizations built on them, group by file so each change is one coherent
review, defer pure cleanup until behavior is stable.

---

## 1. Wave overview

| Wave | Theme | Items | Type | Parallel? | Blocks | Status |
|---|---|---|---|---|---|---|
| 0 | Safety net (tests + baseline) | — | test | no | Waves 1–5 | ✅ done |
| 1 | Blocker + native correctness | #1–#5 | native (C++) | ∥ Wave 2 | — | ✅ done |
| 2 | Data integrity | #6–#9 | store / GGUF | ∥ Wave 1 | — | ✅ done |
| 3 | UI performance | #10–#15 | Compose | ordered | — | ✅ done |
| 4 | Release hardening | #16 | build/config | ∥ any | publish | ⏸ deferred |
| 5 | Cleanup / dead code | — | mixed | after 1–3 | — | ✅ done |

Critical path: **Wave 0 → #10 → #11/#12/#13**. Waves 1 and 2 are off the
critical path and fully parallelizable.

```
Wave0 ──► Wave1 (native)      ∥  ──► Wave4 (release gate)
       └─► Wave2 (store)      ∥
       └─► Wave3: #10 ─► #11, #12, #13
                    └─► #14 (∥ after #10)
Wave1..3 ──► Wave5 (cleanup last)
```

---

## 2. Wave 0 — Safety net ✅ done

Do this before touching code, or the fixes are unverifiable.

- Add/confirm behavior-pinning tests: Room in-memory tests for
  `ChatHistoryRepository` / `RemoteProviderRepository` / `LocalModelRepository`;
  a JVM fixture test for `GgufParser`; a Compose UI test counting recompositions
  on the chat screen.
- Capture a baseline: release build + short macrobenchmark of streaming one
  response, so the Wave 3 gains are measurable.

**Blocks:** Waves 1–5.

---

## 3. Wave 1 — Blocker + native correctness ✅ done

All in [droidllm_jni.cpp](../engine/impl/src/main/cpp/droidllm_jni.cpp); bundling
into one PR avoids repeated review churn and lets the correctness fixes be
exercised by the new guards.

| # | Sev | Item | Location |
|---|---|---|---|
| 1 | 🔴 | Guard every JNI entry with `try/catch(...)` returning `RESULT_ERROR`; a `std::bad_alloc` currently aborts the process | [droidllm_jni.cpp L652-809](../engine/impl/src/main/cpp/droidllm_jni.cpp#L652-L809) (also 841-995, 1073-1241) |
| 2 | 🟡 | Clear the cancel flag at `generate` entry — a stale flag aborts the *next* run on the same handle (depends on #1 so the clear sits inside the guarded body) | [L831-859](../engine/impl/src/main/cpp/droidllm_jni.cpp#L831-L859) |
| 3 | 🟡 | Make the sink `jmethodID` per-handle (or cache a class ref per sink); delete the dead `g_sink_class` global ref | [L193-214](../engine/impl/src/main/cpp/droidllm_jni.cpp#L193-L214) |
| 4 | 🟡 | Correct UTF-8 → modified-UTF-8 (CESU-8) for token/string output; astral chars (emoji) currently mojibake | [L238-249](../engine/impl/src/main/cpp/droidllm_jni.cpp#L238-L249), [L1273](../engine/impl/src/main/cpp/droidllm_jni.cpp#L1273) |
| 5 | 🟢 | Minor pass: unchecked JNI array/string results, dead `kLoadOutOfMemory`, `n_threads_batch=0` default, misleading `batch=/ubatch=` log, negative accel `best_score` | [L61-99](../engine/impl/src/main/cpp/droidllm_jni.cpp#L61-L99), [L63](../engine/impl/src/main/cpp/droidllm_jni.cpp#L63), [L781-782](../engine/impl/src/main/cpp/droidllm_jni.cpp#L781-L782), [L804-807](../engine/impl/src/main/cpp/droidllm_jni.cpp#L804-L807) |

**Verify:** stream emoji/astral text; cancel-then-regenerate on the same handle;
force an allocation-failure path.

---

## 4. Wave 2 — Data integrity ✅ done

| # | Sev | Item | Location |
|---|---|---|---|
| 6 | 🟡 | Atomic secret write: temp file + `renameTo` in `persist()`; mirrors the downloader's `.part`→move pattern | [KeystoreSecretStore.kt L60-66](../data/store/src/main/kotlin/com/droidllm/data/store/KeystoreSecretStore.kt#L60-L66) |
| 7 | 🟡 | Wrap multi-row mutations in `withTransaction` | [appendMessage/deleteMessagesFrom](../data/store/src/main/kotlin/com/droidllm/data/store/ChatHistoryRepository.kt#L59-L92), [replaceModels](../data/store/src/main/kotlin/com/droidllm/data/store/RemoteProviderRepository.kt#L101-L117), [attachUnpairedProjectors](../data/store/src/main/kotlin/com/droidllm/data/store/LocalModelRepository.kt#L116-L132) |
| 8 | 🟡 | Reject negatives in `readIntOrSkip` U32/I32 branches per its KDoc (feeds `MemoryEstimator`) | [GgufParser.kt L267-276](../core/gguf/src/main/kotlin/com/droidllm/core/gguf/GgufParser.kt#L267-L276) |
| 9 | 🟢 | Add indices (`models.state`/`projectorType`/`updatedAt`); bound `ConversationDao` reads with `LIMIT` | [ConversationDao.kt L45-49](../data/store/src/main/kotlin/com/droidllm/data/store/ConversationDao.kt#L45-L49) |

**Verify:** Wave-0 store tests with a cancel/crash injected mid-mutation.

---

## 5. Wave 3 — UI performance ✅ done

| # | Sev | Item | Depends on | Location |
|---|---|---|---|---|
| 10 | 🟡 | **FOUNDATION:** make `ChatUiState` `@Immutable` (or split the streaming string into its own holder) | — | [ChatUiState.kt L11-186](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatUiState.kt#L11-L186) |
| 11 | 🟡 | Hoist the `chatState` read out of `DroidLlmNav` into the chat destination | #10 | [MainActivity.kt L115](../app/src/main/kotlin/com/droidllm/app/MainActivity.kt#L115) |
| 12 | 🟡 | `remember` the markdown parse; hoist the `Regex` to a top-level `val` | #10 | [AssistantText.kt L104](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/AssistantText.kt#L104), [L248](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/AssistantText.kt#L248) |
| 13 | 🟡 | Gate autoscroll on "user is at bottom" so streaming doesn't fight manual scroll | #10 | [ChatScreen.kt L939-941](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatScreen.kt#L939-L941) |
| 14 | 🟡 | `remember` repository filtering; stable `key`s on the streaming list; eager lists → `LazyColumn` | #10 | [ModelRepositoryScreen.kt L186-204](../feature/library/src/main/kotlin/com/droidllm/feature/library/ModelRepositoryScreen.kt#L186-L204), [L206-334](../feature/library/src/main/kotlin/com/droidllm/feature/library/ModelRepositoryScreen.kt#L206-L334), [ChatScreen.kt L947-959](../feature/chat/src/main/kotlin/com/droidllm/feature/chat/ChatScreen.kt#L947-L959) |
| 15 | 🟢 | Accessibility + memory minors: `contentDescription`, ≥48.dp targets, drop retained bitmaps | #10 | chat/library screens |

**Verify:** Wave-0 recomposition-count test + macrobenchmark vs baseline.

Implemented: `@Immutable` on `ChatMessage`/`ChatAttachment`/`ChatUiState` (#10);
`chatState` moved off the nav root into the repository/storage destinations (#11);
`remember(text)` around `parseMarkdown` and the ordered-list `Regex` hoisted to a
top-level `val` (plus the remote vision/size `Regex`es in the library) (#12);
`derivedStateOf` "at bottom" gate and `key = message.id` on the message list (#13,
#14); `remember` around the repository filtering (#14); `contentDescription` on the
icon-only back/import/attach/remove controls and the import target bumped to 48.dp
(#15). Two parts were deliberately not changed: (a) the eager `Column` +
`forEachIndexed` cards (#14) — each card is one bordered panel, so making its rows
lazy would either break the enclosing-panel design or nest a vertical `LazyColumn`
inside a vertical `scroll`, which Compose forbids, and the remote list is paginated
(`Load more`) so it stays small; (b) dropping the `ChatAttachment` bitmaps held on
already-sent turns (#15) — the engine still needs the trailing turn's image during
generation, so clearing them safely needs a rule tied to the streaming lifecycle
rather than a UI tweak. Verified with `:feature:chat:testDebugUnitTest`,
`:feature:library:testDebugUnitTest` and `:app:compileDebugKotlin`.

---

## 6. Wave 4 — Release hardening (deferred — standalone)

| # | Sev | Item | Location |
|---|---|---|---|
| 16 | 🔴 (release) | Replace the debug keystore with a real release signing config before any store upload | [app/build.gradle.kts](../app/build.gradle.kts) |

Unrelated to the other waves: it is a build-config change that gates publication
only, touches no reviewed code, and can be picked up at any time before a store
upload. The one-off release build used for on-device testing continues to sign
with the debug keystore (so it upgrades debug installs in place).

---

## 7. Wave 5 — Cleanup / dead code ✅ done

Lowest relevance, zero dependents → do last.

- Dead `GgufParser.consume` decode machinery;
  [GgufParser.kt L163-186](../core/gguf/src/main/kotlin/com/droidllm/core/gguf/GgufParser.kt#L163-L186)
- `LeCursor.refill` extra 64 KB copy;
  [GgufParser.kt L130-131](../core/gguf/src/main/kotlin/com/droidllm/core/gguf/GgufParser.kt#L130-L131)
- Duplicated `PRISM_TYPE_IDS`; unused `ConversationMessage.toEntity()`; duplicated
  `formatBytes` (`StorageMaintenance.vacuum` was listed but is **not** dead — kept)
- Deprecated `LocalClipboardManager`; `rememberSaveable` for flags; `Role.Button`
  semantics

Rationale for last: purely non-functional, touches many files, and every earlier
wave is easier to review without this noise.

Implemented: removed the dead `decode` parameter and `Any?` return from
`GgufParser.consume` (every caller passed `decode = false`); moved the shared Prism
check to `GgmlType.prismFormats`, dropping the private `PRISM_TYPE_IDS` copies in
`GgufInfo`/`GgufParser`; deleted the unused `ConversationMessage.toEntity()`;
replaced the three `formatBytes` copies (library, chat runtime screen, download
notification) with one `core:model` `formatBytes`, keeping the runtime screen's "—"
for an unavailable reading as a thin local wrapper; gave `SeekableSource` a
`readInto(target, …)` so `LeCursor.refill` fills its window in place instead of
allocating a throwaway 64 KB array per refill; swapped the deprecated Compose
`LocalClipboardManager` in `ChatScreen` for the framework `ClipboardManager`
(already used in that file to read the clipboard); and made the dialog / rename
field flags `rememberSaveable` so they survive a rotation.

Two findings were left deliberately un-changed: (a) `StorageMaintenance.vacuum` is
**not** dead — `StorageManagerScreen` calls it via `LibraryViewModel.vacuumDatabase`,
so it was kept; (b) the password-reveal toggles stay plain `remember`, so a hidden
field never re-opens revealed after a rotation. `Role.Button` was already present on
every `clickable` in the app (nothing left to add). Verified with `:core:model:test`,
`:core:gguf:test`, `:data:sources:testDebugUnitTest`,
`:feature:library:testDebugUnitTest`, `:feature:chat:testDebugUnitTest` and
`:app:compileDebugKotlin` (`--rerun-tasks`).

---

## 8. Clean areas (no action)

Confirmed sound during review — no changes planned:

- Secrets: Keystore AES-256-GCM, never persisted to Room; password fields masked;
  manifest exports minimal; FileProvider scoped; cleartext allowlist loopback-only.
- `FileDownloader`: resumable (`If-Range`), streaming SHA-256, atomic `.part`→move,
  free-space precheck, `NonCancellable` pause persistence.
- `GgufParser` bounds checks; no SQL injection; `@Relation` reads `@Transaction`;
  no destructive migrations.
- Native resource hygiene: fd `dup`/`fdopen`/`fclose` paired, RAII guards,
  `dlopen`/`dlclose` paired, no hardcoded secrets/paths.
- Lifecycle: bitmap recycling in `PdfPreparer`/`ImagePreparer`,
  `SpeechController.shutdown()` on `onCleared`, `targetFile` path-traversal guard.
