# Chaoshou Muhou (朝守暮候) User Manual

This manual explains how to use the app, not how it works inside. Follow along and tap.

One thing first: Chaoshou Muhou is not a chatbot shell and not a mobile SillyTavern. It is **raising-style companionship**: characters have their own routines and states, reach out to you proactively, remember what matters and let small things fade, and your relationship changes slowly as you spend time together. Character cards and lorebooks are only the doorway to bring a character in.

Current version 0.5.1. This manual only describes features that already work. See also the [Chinese manual](用户手册.md) and the [Japanese manual](user-manual.ja.md).

---

## 1. First launch

### 1.1 Connect a model (the recommended route is paste-a-key only)

The app ships without a model; you use your own model service. Three things to know:

- **Fees are charged by the model provider**: the app itself is free; each reply costs a little usage. Daily chat usually runs a few to a few dozen yuan a month — top up a small amount first.
- **Characters and memories live on your phone**: settings, chats, memories and the journal are stored on this device, not uploaded to any server of ours (there is none).
- **Chat content is sent to your chosen provider** to generate replies; your key stays on your phone. The only other network use: weather lookup if you set cities (Open-Meteo primary, MET Norway backup; city name and coordinates looked up from it only), and GitHub for update checks.

The onboarding's second step gives one recommended route, **DeepSeek**: the endpoint and model name are prefilled and deep thinking is off by default — paste a key, tap "Test connection", and you can chat. No key yet? Tap the tutorial link; the in-app guide walks you through registering, topping up a small amount, creating an API key, and pasting it back.

You can also skip: import characters, browse the journal and scenes first; your progress is kept and you can paste the key later without starting over. The reminder only appears when you actually try to chat, and stays away once dismissed.

To use another model: tap "Use another model" in onboarding, or later go to Me → Model → "+ New profile" and enter the provider's endpoint, model name, and key. Keys never enter backup files.

Connection failures are explained in plain language: **wrong key** (check the paste), **endpoint unreachable** (check the address), **insufficient balance** (top up), **no network** — no error codes. The test also verifies the model name exists at the provider.

You can keep several profiles (primary + fallback; fallback engages automatically) and designate one as the **background model** for memory extraction, diary writing, relationship updates, long-scene summaries, and proactive-message material. If unset or unreachable, it falls back to the chat model.

### 1.2 Create your first character

On the Chats tab tap "+ New character":

**Create your own**: name, age (required; it sets boundaries), gender (female / male / other; pronouns follow), one-line intro, personality, small habits, background (optional), your relationship (stranger, friend, flirting, lover, partner, family, or custom), and optionally the date you met. The relationship sets the starting stage. Everything can be edited later in the profile.

**Import a character card**: pick a SillyTavern card file (PNG or JSON, up to 20 MB). First you get an **import confirmation card** showing what is inside: setting length, greetings and alternates, lorebook counts by rating, regex count, status-panel recognition, and a greeting preview. Nothing is written before you confirm.

If the card carries a **system prompt** or **post-history instructions**, each has a switch on the confirmation card, **off by default**, with length, a risk note, and the original text. Leave them off if unsure; normal companionship is unaffected. You can change them later in the profile's card-instructions section.

Confirm age (required), gender, and relationship, optionally the met date, then confirm the import.

Two notes:

- The card's **greetings do not appear in daily chat**; they live in the small theater, selectable when choosing a scene. Daily chat starts clean and the relationship grows there.
- The card's lorebook comes along; theater-level entries are marked theater-only and flirtatious ones flirt-level, so daily chat is not polluted (see §5).

**Met date**: for lover-type relationships you can enter the day you met; the journal's "day X together" counts from it. Without it, counting starts at creation.

---

## 2. Daily life together

### Chat

Tap a character to chat. Sending clears the input and shows your message immediately; if sending fails, your text returns to the input box for retry. Scroll up for history; time separators appear automatically. There is an emoji button beside the input.

In the conversation list, a **status capsule** next to the name shows the character's current routine state (sleepy, just woke up…), scrolling if long. The chat header shows name, relationship, closeness, and routine state. State follows real time: message late at night and they are sleepy.

### Long-press a message

- **Quote**: reply to that line; a quote bar appears above the input (✕ cancels).
- **Remember this**: pin it as an important memory that will not fade. Use it for preferences, promises, anniversaries.
- **Regenerate**: for their replies only.
- **Delete** (asks first) and **Copy**.

### They reach out first

Each character has a **proactive frequency** (Me → Chat preferences, per character; four levels from never to often), and you can tap "Have TA reach out" to try once — unless frequency is set to never. Proactive messages share small everyday moments fitting the time of day, not customer-service greetings. Checks happen when you open the app; with background keep-alive on (Me → Safety), they are more reliable.

Each character also has **daily life events** of their own, kept consistent across chat, proactive messages, and diary.

### Two-city weather

Set your city (Me → Chat preferences) and the character's city (profile). They know the weather in both places and mention it naturally — never as an unprompted forecast; numbers only when you ask. If lookup fails, they simply do not mention weather.

### Forms of address evolve

Reserved with strangers, your name once familiar, nicknames when close; lover/partner relationships start affectionate. You can set what they call you for each of the five stages in the profile; blank stages use the automatic form (shown in grey). Your name in Me → Chat preferences is the basis (and replaces `{{user}}` in cards); blank means "you".

Your own **gender, pronouns, and one-line self-description** can be set in your identity (and per theater persona). Left blank, the model is told not to infer your gender or body and to follow your own words.

---

## 3. The journal

The Journal tab shows one card per character; red dots mark new diary entries or memories. Inside:

- **Header**: avatar, name, age, intro, relationship, what they call you, routine state, days together.
- **Three-dimension card**: current stage with closeness / trust / initiative bars and plain-language notes, plus what the next stage needs. These are relationship evidence, not chat counts. It also shows **current mood**, which carries across days and settles gradually.
- **This week's life**: what they are busy with this week, today's progress, wish keepsakes, and shared-moment invitations ("Join in" records it as a shared memory; "Next time" defers).
- **Diary excerpt**: yesterday's entry preferred. At most one entry per character per day, written in the background when there is enough material, or manually from the diary page.
- **Nine-tile grid**: Diary; Memory (four layers — fast-forgetting / long-term / fading / archived; tap any memory to edit content and importance, or make them forget it); Unlocks (five stages: new → familiar → close → confiding → exclusive; unlocks are never revoked); Lorebook (§5); Anniversaries; Small theater (§4); Status fields; Regex; Character profile (five collapsible sections: basics / how you get along / what they call you / settings & greetings / danger zone; one-shot mode needs no address terms — your name is used; Save stays pinned at the bottom).
- **TA's heart**: their wishes and small complaints; mark a wish fulfilled to leave a keepsake card in the journal.

Content ratings: the app ships no theater-level content and installs nothing automatically. **The rating itself is the gate** — theater-level lorebook entries and status fields only appear in the theater; daily intimacy follows your relationship setting. Each character has a **theater prompt** box in the profile (empty by default, nothing preset): how they should speak on stage, theater only, cleared means off.

Extension packs come in five kinds: **character** (a new TA moves in, never overwriting a raised one), **story** (scenes, serials, random events), **life** (events, routines, festivals), **rule** (theater/status/regex rules and prompt packs), and **function** (themes and the like; its settings section appears only when installed). Packs can declare **applicability** (all characters / pick on import / specific character packages); the import confirmation shows who it is for, preselected, and you can uncheck. Character packs can carry **initial memories** (shown in preview, source-labelled). Packs may carry an **author signature** — import shows verified / unsigned / mismatch; mismatch only warns, you decide. Content may be **Markdown files** alongside the JSON manifest; older JSON packs remain compatible. Uninstalling removes only what the pack brought.

---

## 4. The small theater

A separate space where you **perform together** — daily life is living, the theater is acting a scene; the two do not pollute each other. Entry: journal grid "Small theater", or chat header menu.

### Choosing a scene

First pick **Card opening** (the card's greetings) or **Scene opening** (choose a scene to improvise). The two cards are equal height with counts on their own line. Swipe the cards below to choose; "Start" stays grey until you pick. An unfinished show sits at the top for resuming. Choose who you are below; the footer always summarizes your picks.

- **Card opening**: swipe greetings; edit, delete, or add right there.
- **Scene opening**: swipe scenes (name, rating, intro, source: preset / yours / pack). "+ New scene" writes your own. Editing a preset or pack scene saves your version; the pack itself is untouched.
- Preset scenes unlock by relationship stage; locked ones are visible with the reason. Any scene can be deleted (asks first, permanent), except date/stage-unlock scenes.
- Replies stream in by default (toggle in Chat preferences). Three short choices appear each round (toggle globally or per show); if the model gives none, a background model fills in plot-fitting ones. Choices restore on resume.
- **Serial story packs**: chapters unlock in order; finishing a chapter shows a settlement card (key choices, next chapter, endings collected). Manual curtain does not count as completion.
- Life packs add festivals, growth routes, tone packs, and memory traits — imported under Me → Extension packs, toggled per character. Memory-trait multipliers work internally; the UI shows plain-language character only.

### Who you are in the scene

Default "Myself", or pick one of your identities (managed in Me → user info, optionally bound to a character), or a temporary identity for this show only (not saved). `{{user}}` becomes that name; identity cannot change mid-show and never leaks into daily chat.

### On stage

- **Palette**: warm paper / dark tea ink toggle, remembered.
- **Narration vs. dialogue** are typeset apart (italic narration, larger dialogue), split even within a paragraph.
- **Short choices**: tap one as your line or action, or type your own. Send failures keep your line for retry.
- **Status panel**: collapsible at top; numbers as bars, text as rows. Card-provided fields win when recognized; otherwise a default panel shows and card status blocks are stripped from the text. Fields filter by scene rating. Manage fields in the journal's Status fields.
- **Leave** anytime; the show is saved for resuming. Long shows carry early plot in context, though extremely long ones may truncate the very beginning.

### Curtain

Curtain asks first. For serials, manual curtain does not unlock the next chapter; reaching the end condition settles automatically. Choose: keep performing; end and carry the afterglow into daily chat; or end and leave it in the theater. Both endings show an afterglow page first.

---

## 5. Lorebook and regex

A lorebook is the character's setting collection: entries with keywords and content. Mention a keyword and the entry joins the context — they "remember" it. Entry: journal grid "Lorebook". Add entries, import a SillyTavern lorebook, edit keywords/content, toggle, delete. Keywords are comma-separated; any one hits. At most 5 hit entries join per turn, earlier ones first.

Each entry is rated **daily / flirt / theater-only**. Daily works everywhere; flirt works in flirt-and-up theater and joins daily chat by relationship stage; theater-only stays in theater-rated scenes. Import rates by whole card and says so on the confirmation card; fix a wrong rating by tapping the three levels in the list — manual ratings are never overwritten. Ratings are labels; content you import is your responsibility.

Advanced triggers from cards are read in and editable: **secondary keywords** (both must appear), **constant** (every turn; use sparingly), **probability** (0 never, 100 always; in-between is stable within a conversation), **depth** (only recent messages count; 0 = unlimited).

Regex rules apply in the theater only (text replacement, usually from cards). Manage them in the journal grid "Regex". Lookaround-heavy patterns are unsupported: they import but silently do nothing on stage.

---

## 6. Data and backup

All data is local; there is no server. **Installing over the old version keeps your data.**

Me → Data & Backup:

- **Export backup**: one JSON file with all characters (avatars, chats, memories, lorebooks, diaries, theater shows, anniversaries, serial progress), your name/city, model profiles (no keys), packs and attachments. Optional passphrase encryption (AES-256-GCM); **a forgotten passphrase cannot be recovered**. Keys never enter backups; app lock must be re-set on a new phone. Oversized avatars are skipped and reported.
- **Import backup** (up to 50 MB): encrypted backups ask for the passphrase first; a wrong one errors without touching existing data. Then choose **merge** (backup characters added as new; your name/city/model profiles are replaced by the backup's) or **overwrite** (replace everything; asks first — export a current backup before). Skipped invalid items are reported, never silently dropped. Failed imports never damage existing data.
- **Per-character export/import**: one character with avatar, chats, memories, lorebook, diary; optional encryption; imports as a new character without touching global settings. Feeding a full backup to the single-character entry gives a clear prompt.

New phone: export on the old phone → transfer the file → install, set up the model → import (passphrase if encrypted). Avatars return; keys must be re-entered. App data does not ride system cloud backup or device transfer, by design.

Each model profile has a **deep-thinking** level (off / low / high, default off; DeepSeek only — its default is on and slow).

---

## 7. FAQ

**Card import fails?** Check it is a complete SillyTavern card (PNG or JSON, ≤20 MB). Fake PNGs and broken JSON are rejected clearly. Nothing is written during confirmation, and existing data is never damaged by a failed import.

**Replies feel like customer service?** Try a model that chats better; write personality as concrete habits ("laughs when nervous" beats "cheerful"); early stages are reserved by design and open up over time.

**Controlling cost?** Money goes to your model provider. Background work (life events, memory extraction, proactive messages, diary) also calls the model; more characters cost more. Use a cheap model for daily chat, keep constant lorebook entries few, and note long theater shows cost more than daily chat.

**Crash?** Reopen — data is almost certainly intact. To report: Me → Run log → Export log (redacted, no keys). Reopen once first so the crash stack joins the log.

**Upgrading loses data?** No — install over. The app checks for updates on launch (or Me → Check for updates) and shows plain-language release notes with one-tap download. First time, Android may ask you to allow installs from this app.

**Locking the app?** Me → Safety → App lock: 4–6 digit PIN plus optional fingerprint (shortcut only; PIN is the fallback). No recovery if forgotten. Auto-lock grace (1/5 minutes) is measured by real background time, even if the process was killed. Background keep-alive also lives in Safety: notification permission is requested properly, and battery/autostart guidance matches your phone brand.

**Chat and background extraction both on DeepSeek with different keys — will they block each other?**
No. Each key makes its own requests and the provider rate-limits per key, so background memory extraction never stalls your chat. Sharing one key may queue briefly but never breaks. A separate background key is optional polish, not a requirement.

---

Questions? Check the run log first, then bring it to the developer. Enjoy your time together.

## What's new in 0.5.1: hold-to-talk entry temporarily hidden

- **Hold-to-talk dictation**: on-device system recognition was too slow, so the mic entry in chat is temporarily hidden (code kept, to return after optimization); no microphone permission is requested while hidden. Use your keyboard's voice input instead. Unrelated to the TA voice (TTS) key.

## What's new in 0.5.0: daily fact sheet, everyday topics, bundles, hold-to-talk

- **Daily fact sheet**: where TA is today, what they're busy with, mood, unfinished small things, and agreements — five items max, shared by chat, proactive messages, and diary, with yesterday's summary carried over. Internal only: no screen, nothing to configure. Off automatically in light/one-shot modes.
- **Everyday topics**: TA picks one small thing from their life line, unfinished items, shared-moment invites, keepsakes, your plans, or likes to start a topic — one at a time, dropped if you don't pick it up; talked-out topics stay cooled.
- **Bundle import**: pick a bundle zip (packed by the Zhaoshou Muhou tool) under Me → Extensions → Import. Review the list, select packs, then confirm who each pack is for one by one; bad packs, fingerprint mismatches, and missing packs are skipped with reasons, with a summary at the end. Single-pack import is unchanged.
- **Hold-to-talk dictation**: hold the mic left of the chat input, speak, release, and the text lands in the input box for you to confirm before sending. No recordings are stored and TA only receives text. (Entry temporarily hidden from 0.5.1, see below.)

## What's new in 0.4.1: clearer weather errors, voice only on proactive messages

- **Weather**: dual-source lookup — when the Open-Meteo primary is rate-limited or down, the app automatically switches to MET Norway (Norwegian Meteorological Institute) as backup, and each line under Settings weather lookup labels its source (source: Open-Meteo / backup source: MET Norway). If both fail, Settings says why in plain words (rate limit, service down, city not found, or network problem); failures are logged and retried only after a backoff. If the city wasn't found, write its full name and check manually. Weather data sources: Open-Meteo and MET Norway (CC BY 4.0).
- **Voice**: voice only rides on proactive messages. Ordinary text replies have no play button, and lots-of-voice no longer synthesizes daily replies; the three frequencies govern proactive messages only (below).

## What's new in 0.4.0: TA's voice, model page, scheduled wake-ups

- **TA's voice**: under Me → Chat preferences → TA's voice, pick a provider (Volcano Doubao recommended / Fish Audio / MiniMax / custom OpenAI-compatible), enter the endpoint (blank = default), key, model, and default voice, then preview one line. Proactive messages that carry voice can be tapped to listen; ordinary text replies have no voice button, and text always stays, and synthesis failures explain why (bad key, low balance, wrong voice ID) without affecting text chat. The same voice message is cached on the phone, so replaying doesn't charge again.
- **Voice frequency** (proactive messages only; daily replies are always text): Text only (proactive stays text) / Occasional voice (default; about one in three proactive messages carries voice) / Lots of voice (every proactive message carries voice, highest cost). Each TA's own voice ID goes in the character profile under Basics; blank uses the default voice.
- **Fees and privacy**: voice fees are charged by the provider per character — Volcano Doubao is about ¥0.3 per 1,000 Chinese characters (per provider billing). The message being read is sent to your chosen voice provider; the voice key stays only on this phone, is excluded from backups, and importing a backup never overwrites it. Nothing is sent when voice is unconfigured or set to text only.
- **Model page redesign**: a key-status bar up top (red = can't chat yet, with shortcuts to fill the key and the tutorial; green = ready), a "Who's working now" card for chat/background/deep thinking with temperature, follow switch, and thinking levels in their rows, profile cards with a full-width key-status row, and the long explanations folded below.
- **Scheduled wake-ups**: no more persistent "guarding in the background" notification; the app wakes about every half hour to check proactive messages and only notifies when TA reaches out. It can be turned off under Me → Safety → Background guard; proactive messages may then wait until you open the app. Strict phones (e.g. Honor) may still delay or drop wake-ups; battery whitelist and autostart guidance remain recommended.

## What's new in 0.2.5–0.3.4

- **UI language (0.2.5)**: built-in Chinese/English under Me → Preferences → Language; other languages via imported language packs. Interface only — TA's reply language follows the character.
- **Refreshed interface (0.2.6)**: conversation list with tinted avatar rings, colored status capsules, unread counts, recent-first ordering, small round add button; centered chat title; journal nine-tile grid with Wishes (character profile is in the chat page's top-right menu); diary flips one page at a time.
- **Memory personality (0.2.6)**: five tiers (strong / forgetful / sweet-only / grudging / balanced), chosen at creation, shown on import preview, journal and profile; multipliers stay internal.
- **Privacy policy (0.3.0)**: offline and bilingual under Me → About, matching the website.
- **Daily feel (0.3.0–0.3.4)**: no question-after-question replies; diary dates match content (after midnight counts as that day); topic cooldown; set "what TA likes" in the profile as rotating topic anchors; emoji frequency follows personality.
- **Model & backup (0.3.2)**: the connection test sends a real minimal message and only passes on an actual reply, failures split into key / model name / balance; importing a backup no longer wipes your local key.
- Getting started is now its own page: [getting-started tutorial](getting-started.en.md); FAQ is section 7 of this manual.
