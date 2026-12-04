# 06 — UX Flows

**Status:** Slice 3 in progress · **Modules:** `:feature:library`, `:feature:chat`

The guiding rule: **the user picks a model, never an engine.** Everything about quantization, forks,
and projectors is either automatic or surfaced as plain-language guidance.

---

## 1. Screens

| Screen | Purpose |
|---|---|
| **Splash** | Designer mark, wordmark and tagline, with a **Get started** button pinned to the bottom; stays until tapped. With the licensing gate on, a checkbox accepting the Hugging Face and ModelScope terms must be ticked first |
| **Model Repository** | Search HF & ModelScope, filter local/remote models, import files, load or remove models |
| **Storage Manager** | Actual model/database/cache usage, model removal, RAM release, database vacuum |
| **Model detail** | Size, quant, architecture, vision badge, **estimated RAM**, download/import action |
| **Chat** | Multi-turn conversation, streaming output, history drawer, images, personas, sampler controls |
| **Runtime settings** | Load-time knobs: decode threads, context window and the KV-cache "Save memory" preset (applying reloads the model) |
| **Context inspector** | How full the loaded model's context window is, from the engine's last run |
| **Settings** | Hugging Face access token (`HF_TOKEN`), the Wi-Fi-only download gate and "read replies aloud"; source preference, preset defaults planned |

Every screen draws edge-to-edge (`targetSdk 35`). The chat surface inherits its insets from Material 3
`Scaffold`; the library surfaces — `ModelRepositoryScreen`, `StorageManagerScreen`, `SettingsScreen` —
apply `WindowInsets.systemBars` themselves so the top bar clears the status bar and the last row
clears the navigation bar.

The launch surface is a Compose overlay (`:app:ui/SplashScreen`) drawn on the app's deep-navy colour
over the already-built navigation graph. It shows the designer's transparent mark
(`res/drawable-nodpi/splash_logo.png`), the wordmark and the tagline, and a **Get started** button
above the navigation bar. There is no timer: the splash stays up until the user taps the button, then
fades into the app (`MainActivity`, dismissal kept in `rememberSaveable` across a rotation).

With the **licensing gate** on (the `LICENSE_GATE` build flag in `:app/build.gradle.kts`), a checkbox
row sits above the button and **Get started** stays disabled until it is ticked; the sentence links
the hub names to the [Hugging Face](https://huggingface.co/terms-of-service) and
[ModelScope](https://modelscope.ai/protocol/Terms-and-Condition) terms. The acceptance is written to
`AppSettings.licenseAccepted` so the gate asks once — the splash is shown on every launch, and a
returning user sees the button with no checkbox. With the flag off the row is absent and the button
behaves as before.

The Android 12+ **system** splash is suppressed so the Compose splash is the only launch screen:
`Theme.DroidLlm` sets `windowSplashScreenBackground` to the same navy, points
`windowSplashScreenAnimatedIcon` at a fully transparent drawable (`res/drawable/splash_icon_blank`),
and shortens `windowSplashScreenAnimationDuration` to `0`. The system therefore contributes nothing
but the app's colour — no white flash and no stray launcher icon.

## 2. Browse & download

1. Search a selected source (Hugging Face or ModelScope); repository results show source tags and, once
   files are listed, the GGUF size and an estimated memory requirement. Each available row also shows
   the **repository total** (`≈ X GB total`) — the whole repo, every quantisation included, not the
   file a download would fetch. ModelScope reports it in the search itself; Hugging Face does not, so
   those rows fill in a moment later as a bounded background lookup answers (four at a time,
   `LibraryViewModel.fillSizes`).
2. Opening a model lists its `.gguf` files with quant labels and sizes.
   - If the model is a **vision LM**, its sibling `mmproj` files are listed and **preselected**
     ([03-sources-and-store.md §6](./03-sources-and-store.md)).
3. Download runs in the foreground service with progress; **license acceptance gates the start** for
   gated repos. A gated Hugging Face repo answers 401/403 without a token, so the start is blocked
   until one is saved in **Settings**; the file dialog offers **Add token in Settings** as the action.
4. On completion the file is parsed; if it needs a projector that is missing → inline
   `E_MISSING_PROJECTOR` guidance with the matching file offered.

## 3. Local import

1. Pick a `.gguf` via the system picker.
2. The app parses the header and branches:
   - **LM**: add to the library; if the quant/arch implies vision, prompt to attach an `mmproj`
     (pick a file or download the sibling).
   - **Projector**: prompt to pair with a compatible LM already in the library.
   - **Split part**: offer to add the remaining parts; show completion status.
3. Invalid/corrupt files show a specific parse error ([01-gguf-parser.md §7](./01-gguf-parser.md)).

The Model Repository screen is the single entry point for remote search, local import, installed
models, and Storage Manager. The Storage Manager's model total is derived from stored model-file
sizes; database usage includes SQLite sidecars, and cache usage is measured from the app cache
directory. The current inference KV cache is RAM-only, so **Clear KV cache** unloads the active model
session instead of deleting a fictitious disk cache. Database vacuum preserves all records.

Removing an installed model is offered on the repository row itself, beside **Load**, and in the
Storage Manager; both raise the same confirmation (`RemoveModelDialog`). An app-managed download is
deleted with it, while a file the user imported is only dropped from the library, leaving the
original untouched. A model that is still downloading must finish first.

## 4. Chat

- **Layout**: a compact model/context header, transcript, and a pinned **Ask anything…** composer.
  The top-left menu opens Recent chats and Options; the app name lives in the drawer, not beside the
  menu button. The activity resizes for the keyboard so the transcript remains visible and the
  composer stays docked above the keyboard.
- **Multi-turn**: every send resends the whole conversation so the model sees earlier turns
  ([04-engine-api.md §1.1](./04-engine-api.md)). The UI keeps no separate "memory" — the transcript
  *is* the context.
- **Streaming**: tokens render as they arrive; a **Stop** control cancels via the coroutine scope.
- **Message actions**: long-press a message for **Copy**; an assistant reply (or a failed one) offers
  **Retry**, which trims the transcript back to that turn and re-generates it.
- **Assistant output**: `<think>…</think>` is separated from the answer and collapsed by default.
  Answers render common Markdown (headings, lists, emphasis, inline code, and fenced code blocks);
  code blocks are horizontally scrollable and have a **Copy code** action.
- **History**: a navigation drawer lists saved conversations, most-recently-active first, with
  **New / Open / Rename / Delete**. A conversation row is created lazily on the first send, so
  abandoned drafts leave nothing behind; opening the app reopens the newest chat.
- **Persistence**: conversations and their messages are stored in Room
  ([03-sources-and-store.md §7](./03-sources-and-store.md)). Only text is persisted — **attached
  images are not saved** (a folded-in document *is* text, so it is), and a reopened conversation shows
  the words but not the pictures.
- **Options**: **Response style** selects a preset for this chat; **Extra instructions** is optional
  guidance the model follows. These replace the technical labels "persona" and "system prompt" in the
  chat surface. **Response controls** explains that its values change answer variety; on a reasoning
  model it also carries a **Think before answering** switch at the top. Vision-only
  photo detail and projector memory controls also live here, not above the composer.
- **Attachments**: a single composer action opens a menu. **Add a document** is always offered;
  Photos, Camera, and Paste appear when the loaded model is vision-capable. A picked text file is
  folded into the message being written, so it becomes ordinary prompt text and is saved with the
  message. It is size-checked before it is accepted — a file larger than the whole context, or larger
  than the share a document may take (65% of the window in a fresh chat, 50% once context has already
  been used), is refused with a popup explaining the limit rather than silently truncated.
  **Attached images are the exception**: they are not persisted (see below).
- **Scanning a PDF**: when the loaded model is the Unlimited-OCR-2 pair (`deepseekocr`), **Add a
  document** also accepts a PDF — its MIME types widen from `text/*` to also allow `application/pdf`.
  Each page is rendered and read by the OCR model once (up to the first 10 pages), and the recovered
  text is saved to a file the user names in the system save dialog — it never enters the chat, so the
  page images and the text both stay out of the context. A running scan shows **Scanning page N of
  M…** in the header. Scanning needs the OCR model's projector and the app holds one model at a time,
  so a PDF picked with any other model loaded is refused with "Load the OCR model to read a PDF."
- **Runtime & context**: a **Runtime settings** screen edits the load-time knobs — decode threads, the
  context window and the KV-cache "Save memory" preset (off / `Q8_0` / 2-bit) — and applies them by
  reloading the model (`docs/04-engine-api.md` §3); a
  **Context inspector** shows how full that window is. The inspector's figures come from the engine's
  `Stats` event (prompt + generated tokens, tok/s), since the app cannot tokenize on its own. Both are
  reached from the chat top bar.

## 5. Error surfaces (plain language)

| Situation | Message | Action offered |
|---|---|---|
| Unsupported projector type | "This projector type isn't supported yet. Try a Qwen3-VL, Qwen2-VL or Gemma3 vision model." | Browse supported models |
| Projector/LM mismatch | "This projector doesn't match the language model." | Download the matching `mmproj` |
| Audio-only projector | "This projector is for audio input, which isn't supported." | — |
| Missing projector | "This vision model needs its projector file." | Download sibling `mmproj` |
| Not enough memory | "Not enough memory to load this model (~X GB needed)." | Suggest smaller quant/model |
| Unknown quantization | "Unrecognized quantization; it may not load." | Warn, allow try |
| Download blocked by Wi-Fi-only | "Wi-Fi only is on. Connect to Wi-Fi, or turn it off in Settings, to download <name>." | Open Settings |
| Not enough free space | "Not enough free space for <name>: it needs X, but only Y is free." | Free space / remove a model |
| Gated repo refused download (401/403) | "The source refused the download. If this model is gated, add a valid Hugging Face token in Settings and accept its licence on huggingface.co." | Open Settings |
| Search or file listing failed (401/403) | "Couldn't search <source>. The source refused the request. If this model is gated, add a valid Hugging Face token in Settings." | Open Settings |
| Search or file listing failed (other status) | "Couldn't search <source>. The source is not answering right now. Try again in a moment." | Retry |
| Search or file listing failed (no connection) | "Couldn't search <source>. Check your connection and try again." | Retry |
| Source response could not be decoded | "Couldn't search <source>. The source sent a response that could not be read. Try again." | Retry |

Never show a raw OOM or a native stack trace. The same rule covers a parser failure: a
`SerializationException` reads as "Unexpected JSON token at offset 49164 … Expected start of the
array '[', but had 'n' instead at path: `$.Data.Model.Models[6].Tasks`", which names no problem the
user can act on. `LibraryViewModel.sourceFailureReason` replaces it, and the underlying tolerance for
a `null` list belongs in the source (`docs/03-sources-and-store.md` §3).

## 6. First run & permissions

- Request notification permission (foreground download service).
- No storage permission needed for content-URI imports (SAF).
- Explain once, in plain terms, that models run **on-device** and nothing is uploaded.

## 7. Empty & edge states

- **No models yet**: point to the browser and to the import action.
- **Model downloaded, part missing**: library shows "2 of 3 parts — tap to finish".
- **Model in ERROR**: show the specific reason + the action from the error table.
