# Chaoshou Muhou (朝守暮候)

[中文](README.md) | **English** | [日本語](README.ja.md)

A single-user, multi-character AI companionship app for Android. It is not another SillyTavern: character cards and lorebooks are just the doorway to bring characters in. The core is **long-term, raising-style companionship** — a character's personality, forms of address, and relationship with you evolve as you spend time together; they reach out to you proactively, remember what matters, and let small things fade.

Current version: 0.5.1 (early development; features and UI are still changing quickly).

New here? See the [getting-started tutorial](docs/getting-started.en.md) (model setup, your first TA); details and FAQ are in the [user manual](docs/user-manual.en.md).

**Docs**: [Getting started](docs/getting-started.en.md) · [User manual](docs/user-manual.en.md) · [用户手册](docs/用户手册.md) · [ユーザーマニュアル](docs/user-manual.ja.md) · [Extension-pack developer guide (Chinese)](docs/extensions/扩展包开发手册.md) · [Changelog (Chinese)](CHANGELOG.md)

## Screenshots

<p align="center">
  <img src="docs/images/characters.svg" width="220" alt="Character list (design mockup)" />
  <img src="docs/images/chat.svg" width="220" alt="Daily chat (design mockup)" />
  <img src="docs/images/journal.svg" width="220" alt="Journal detail page (design mockup)" />
</p>
<p align="center"><em>Character list · Daily chat · Journal detail page (illustrations of the current UI; characters and dialogue are examples)</em></p>

<p align="center">
  <img src="docs/images/theater.svg" width="220" alt="Little theater co-performance (design mockup)" />
  <img src="docs/images/anniversary.svg" width="220" alt="Anniversaries (UI illustration)" />
</p>
<p align="center"><em>Little theater co-performance (design mockup) · Anniversaries (UI illustration)</em></p>

## Design principles

- **Lifelikeness first**: daily-routine status follows real time, forms of address grow closer gradually, and proactive messages feel like sharing small everyday moments rather than customer-service greetings.
- **Long-term continuity**: layered memory (fast-forgetting / long-term / fading / archived) — small things fade, important things stay. Journal, diary, and memories are visible to you.
- **Daily life vs. small theater**: everyday chat stays grounded in daily life; the small theater is a separate space where you perform scenes together with the character. Flirtation in daily chat follows the relationship setting, and theater-level content stays inside the theater.
- **On-device first**: a single APK with an embedded Rust backend. No remote server; your data stays on your phone.

## Features (0.5.1)

- Multi-character raising-style companionship: import SillyTavern character cards or create your own; import and edit lorebooks (world books); confirm gender (female / male / other) on creation or import, and pronouns follow across the app (she / he / TA)
- Daily chat with real-time awareness; long-press a message to quote it, pin it as an important memory, regenerate, delete, or copy
- Routine status and status capsule: see what a character is doing now in the character list, chat header, and journal; it changes with the time of day
- Gradual forms of address: reserved when you are strangers, growing more affectionate in stages as you get closer; you can set what a character calls you for each of the five stages in the profile, leaving a stage blank to keep the automatic form
- Proactive messages: per-character frequency, favoring small everyday shares that fit the time of day
- Five-stage unlocks: new / familiar / close / confiding / exclusive, tied to closeness, trust, and initiative as evidence (not chat-turn counts); relationship type sets the starting stage and can be adjusted manually; unlocks special forms of address, dates, and new theater scenes, with relationship-change notes in the journal; unlocks are not revoked if things cool down
- Journal detail page: large avatar and one-line intro, a compact three-dimension card (bars plus plain-language notes) and yesterday's diary excerpt up top, and a nine-tile entry grid below (diary / memory / unlocks, lorebook / anniversaries / small theater, status fields / regex / wishes; character profile lives in the chat page's top-right menu) that adapts to two columns on small screens or large font sizes
- Four-layer memory and automatic diary: at most one entry per character per day, generated in the background only when there is enough material, with a red dot on the journal when done; manual diary writing remains
- Anniversaries: its own page — days since you met, plus yearly dates you record
- Small theater: co-perform scenes with the character — one-line choices that never parrot the dialogue; a default status panel (card-provided fields first, otherwise generated from personality / stage / scene; fields can be added, edited, or toggled; numbers render as bars, text as rows); narration in grey-brown italics and dialogue in warm white, split within a paragraph so actions and lines never blur; on ending, optionally carry the afterglow into daily chat or leave it in the theater; long scenes can be paused and resumed from "unfinished"; switch who you are in the scene ({{user}}); deep lorebook triggering (secondary keywords, constant entries, probability, depth); alternate greetings from imported cards are selectable when choosing a scene and stay in the theater; preset scenes can be deleted (deletion is permanent); theater choices can be turned off under Me → Chat preferences → Small theater; openings can be edited or deleted right in the scene picker list; ending a scene asks first, so a stray tap cannot cut it short
- Import confirmation page: preview card contents before importing (world-book counts, regex rules, status-bar recognition); system prompt / post-history instructions only take effect when checked (off by default, guarding against crafted cards), and can later be viewed, edited, or restored to the card original in the character profile

- Memory correction / deletion: open a memory in the journal to edit its content and importance, or make the character forget it

- Persistent emotional state: moods carry across days and settle gradually; the journal shows the current mood and why

- Life-event pool + dual-city weather: the character has small daily events of their own, kept consistent across shares, diary, and chat; you and the character each set a city and they know the weather in both, with a manual weather check in Settings

- Settable first-met date; messages clear and appear immediately on send; theater warm-paper / dark-tea-ink themes switchable and remembered; scene picking jumps first with a curtain loading state

- Backup robustness: large backups restore, skipped items are reported on import/export, file-picker fallbacks; avatars travel with backups; exports can optionally be passphrase-encrypted (AES-256-GCM, your choice), API keys never enter backups, and app data is excluded from system cloud backup
- Polish guards: status-block/asterisk residue stripped from replies, status fields filtered by scene rating (no theater-level fields in daily scenes), weather kept as background awareness instead of unprompted broadcasts, opening preview follows your pick with locked openings masked, openings editable/deletable, and you can set exactly what a character calls you

- Smoothness: paged chat loading, opens straight at the latest message, WeChat-style time separators; chat and journal tabs are visually distinct and Back returns to where you came from
- Content ratings & plugin packs: the rating itself is the gate — there is no content switch; each character has their own theater prompt (empty by default, written by you or filled from an imported card); daily flirtation follows the relationship, theater-level stays in the theater
- App lock (password + fingerprint)
- Backup and restore, per-character import/export (under Me → Data & Backup)
- In-app updates (checks GitHub Releases; the update dialog shows the release notes)
- Viewable/exportable run log (redacted)

- Serial story packs: plugin scenes carry chapter order, goals, end conditions and choice flags; chapters unlock in order, finishing a chapter shows a settlement card (key choice / next chapter / ending collection), and manual curtain does not count as completion. Sample pack 《雨季来信》 v1.1.0
- Plugin zip containers: plugin.json at the root plus scene-image attachments shown in the picker and on stage, with zip-bomb and path-traversal guards; plain JSON import unchanged
- Theater choices that follow the plot: a background model fills in choices when the main model gives none, choices restore on resume, per-show choices toggle and warm-paper button at the bottom, Leave/Curtain header, titles no longer truncated
- Automatic model retry and send idempotency: one retry on rate limits, 5xx, connection failures and empty replies, with distinct Chinese failure reasons; background jobs yield during chat and back off on failure

## Roadmap

- Later plugins: scene / interaction / personality packs (basic TTS embedded since 0.4.0)
- To evaluate later: prompt-cache optimization, a second cheaper model for background extraction, formal signing, a remote server (only after discussing encryption and accounts)

## Privacy and data

- Characters, chats, memories, and lorebooks are stored locally (SQLite). Nothing passes through any server of ours — this project has no server.
- Network traffic goes to only four places: **the model API you configure yourself** (chat content is sent to that provider); **the voice provider you choose**, when voice is configured (the message being read is sent for synthesis); a weather service when cities are set (Open-Meteo primary, MET Norway backup; only the city name and coordinates looked up from it, never real-time location); and GitHub for update checks.
- Model API keys stay on the device; backup files never contain keys.
- You need your own model API. The app supports OpenAI-compatible `/chat/completions` endpoints, prefilled with DeepSeek (`https://api.deepseek.com`) by default; multiple model profiles with primary/fallback are supported.

- Theme packs and random-event packs; per-character mode presets (long-term raising / light companionship / one-shot story) with individual toggles; font-size settings and a denser conversation list
- First-launch onboarding (welcome → add a model → create your first TA → done); a weekly life line for each TA, wish keepsakes, and shared-moment invitations in the journal
- Your own gender/pronouns in your identity (and per theater persona) — never inferred when left blank; character gender is confirmed on import instead of defaulting to female
- Background keep-alive with proper notification/battery/autostart guidance; custom quiet hours; update dialog with plain-language release notes
- **Daily fact sheet + everyday topics (0.5.0)**: where TA is today, what they're busy with, mood, unfinished small things, and agreements — five items max, one internal sheet shared by chat, proactive messages, and diary, with yesterday's summary carried over; TA picks one small thing from their life line, unfinished items, shared-moment invites, keepsakes, your plans, or likes to start a topic, drops it if you don't pick it up, and cooled topics stay cooled
- **Bundle import (0.5.0)**: one zip with several extensions (tool bundle format) imports directly — review the list, then confirm who each pack is for one by one; bad packs are skipped with reasons and a summary at the end; zip-bomb and path-traversal guarded
- **Hold-to-talk dictation (entry temporarily hidden)**: added in 0.5.0, but on-device recognition was too slow, so the mic entry in chat is hidden from 0.5.1 (code kept, to return after optimization); no microphone permission is requested while hidden — use your keyboard's voice input instead
- **TA's voice (0.4.0)**: pick a voice provider (Volcano Doubao recommended / Fish Audio / MiniMax / custom OpenAI-compatible) under Me → Chat preferences → TA's voice; voice only rides on proactive messages (tap to listen), daily replies have no voice button, text always stays; text-only (proactive stays text) / occasional (about one in three proactive messages) / lots-of-voice (every proactive message) govern proactive messages only, per-character voice IDs; provider fees per character (Volcano about ¥0.3/1,000 Chinese characters), voice key stays on-device and out of backups
- **Model page redesign (0.4.0)**: key-status bar, "who's working now" rows, full-width key status on profile cards, long explanations folded
- **Scheduled wake-ups (0.4.0)**: no persistent notification; wakes about every half hour to check proactive messages and only notifies when TA reaches out; can be turned off (proactive messages may then be delayed), with battery/autostart guidance by brand
- Extension packs in five kinds (character / story / life / rule incl. prompt packs / function): declared applicability scope (all / pick on import / specific character packages), initial memories, Ed25519 author signatures, rule packs with priorities, and Markdown content files alongside the JSON manifest; older JSON packs remain compatible
- Model setup on one recommended route (DeepSeek: address and model prefilled, just paste a key), plain-language connection errors, an in-app key-application tutorial, and browsing/importing before you have a key
- Character profile in five collapsible sections; chat Back always returns to the conversation list; theater "acts" are now called scenes
- UI language: built-in Chinese/English switching (Me → Preferences → Language), other languages via imported language packs; interface only — TA's reply language follows the character
- Refreshed interface: conversation list with tinted avatar rings, colored status capsules, unread counts, recent-first ordering and a small round add button; centered chat title; journal nine-tile grid with Wishes; diary flips one page at a time
- Memory personality in five tiers (strong / forgetful / sweet-only / grudging / balanced): chosen when creating, shown on import preview, journal and profile; multipliers stay internal, never shown as numbers
- Privacy policy: offline, bilingual, under Me → About, matching the website
- Daily feel: no more question-after-question replies; diary dates match their content (after-midnight counts as that day); topic cooldown stops repeating the same subject; set "what TA likes" in the profile as anchors TA rotates topics from; emoji frequency follows personality
- Model & backup: connection test sends a real minimal message and only passes on an actual reply, failures split into key / model name / balance; importing a backup no longer wipes your local key (merge keeps local profiles, same-provider keys carry over)

## Install

1. Download the latest APK from [GitHub Releases](https://github.com/ks051219/tazai/releases).
2. Install over the existing app to upgrade; your data is kept. Requires Android 8.0+ on an arm64 device.
3. Early versions change quickly — exporting a backup from Me → Data & Backup before upgrading is recommended.

## Development and builds

- `android/`: Kotlin + Jetpack Compose frontend (package `com.tazai.app`).
- `server-rust/`: Rust backend (axum + SQLite), embedded into the APK as a native library and reached over loopback.
- Cloud builds run on GitHub Actions (`.github/workflows/android-build.yml`): pushing to `main` runs Rust tests, Android unit tests, builds the native library and APK, verifies the signature, and publishes to Releases.
- Local Rust development: run `cargo test` in `server-rust/`. The Android project builds with Gradle 8.9 / JDK 17 / Android SDK 35 (no Gradle Wrapper is checked in; CI installs it).

## License

This project is licensed under the [MIT License](LICENSE). You may freely use, copy, modify, and redistribute it, provided the copyright and permission notices are retained.

## Notes

Replies are generated by the third-party model you configure, and content limits are governed by that model's own policies; this app does not promise to bypass a model's refusal floor. Only import character cards and lorebooks you have the right to use, and keep your backup files safe.
