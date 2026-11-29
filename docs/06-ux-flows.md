# 06 — UX Flows

**Status:** draft for review · **Modules:** `:feature:browser`, `:feature:library`, `:feature:chat`

The guiding rule: **the user picks a model, never an engine.** Everything about quantization, forks,
and projectors is either automatic or surfaced as plain-language guidance.

---

## 1. Screens

| Screen | Purpose |
|---|---|
| **Browser** | Search/browse HF & ModelScope; source switcher; license display |
| **Model detail** | Size, quant, architecture, vision badge, **estimated RAM**, download/import action |
| **Library** | Local models, import, projector pairing, storage management |
| **Chat** | Multi-turn conversation, streaming output, history drawer, images, personas, sampler controls |
| **Runtime settings** | Load-time knobs: decode threads, context window (applying reloads the model) |
| **Context inspector** | How full the loaded model's context window is, from the engine's last run |
| **Settings** | `HF_TOKEN`, source preference, Wi-Fi-only, preset defaults |

## 2. Browse & download

1. Search or browse a source; results show a **vision badge** and estimated RAM.
2. Opening a model lists its `.gguf` files with quant labels and sizes.
   - If the model is a **vision LM**, its sibling `mmproj` files are listed and **preselected**
     ([03-sources-and-store.md §6](./03-sources-and-store.md)).
3. Download runs in the foreground service with progress; **license acceptance gates the start** for
   gated repos.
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
  images are not saved**, so a reopened conversation shows the words but not the pictures.
- **Options**: **Response style** selects a preset for this chat; **Extra instructions** is optional
  guidance the model follows. These replace the technical labels "persona" and "system prompt" in the
  chat surface. **Response controls** explains that its values change answer variety. Vision-only
  photo detail and projector memory controls also live here, not above the composer.
- **Attachments**: the composer keeps a visible photo action; plus opens Photos, Camera, and Paste.
- **Runtime & context**: a **Runtime settings** screen edits the load-time knobs — decode threads and
  the context window — and applies them by reloading the model (`docs/04-engine-api.md` §3); a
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

Never show a raw OOM or a native stack trace.

## 6. First run & permissions

- Request notification permission (foreground download service).
- No storage permission needed for content-URI imports (SAF).
- Explain once, in plain terms, that models run **on-device** and nothing is uploaded.

## 7. Empty & edge states

- **No models yet**: point to the browser and to the import action.
- **Model downloaded, part missing**: library shows "2 of 3 parts — tap to finish".
- **Model in ERROR**: show the specific reason + the action from the error table.
