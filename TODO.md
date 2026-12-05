# July Assistant — TODO / handoff

Working backlog plus the handoff guide. Read `README.md` for architecture and
build/install steps (section 7 covers **wireless ADB**).

Legend: **P0** must happen before daily use · **P1** important · **P2** nice to
have · **P3** later.

---

## Current state (verified in this workspace)

- `:app:assembleDebug` passes → `AndroidApp/app/build/outputs/apk/debug/app-debug.apk` (~64 MB), version 1.3 (code 4).
- `:app:assembleRelease` passes → `app-release-unsigned.apk` with R8 shrinking
  on. It is unsigned unless `AndroidApp/keystore.properties` exists.
- `:app:testDebugUnitTest` passes → **106 tests**, 0 failures.
  - `ActionPolicyTest` (17): package blocks, password/OTP/PIN pads, click/type risk.
  - `ToolRegistryTest` (9): unique names, required fields exist, schemas valid, risk tiers.
  - `ToolRegistrySubsetTest` (5): keyword tool filtering always keeps `ask_user`
    and drops unrelated tools.
  - `NotificationPolicyTest` (9): OTP/password/bank redaction, false-positive guards.
  - `ContactsHelperTest` (5): ambiguous contact picking.
  - `ContactsRankingTest` (9): E.164 normalisation and ambiguity rules.
  - `GroqSttTest` (3): in-memory WAV header, little-endian samples, empty audio.
  - `NamesTest` (8): hyphen/case/initial normalisation and fuzzy scoring.
  - `LocalCommandsTest` (6): alarm/timer grammar without the model.
  - `CommandSplitterTest` (4): "then" chains keep message bodies intact.
  - `MyPeopleTest` (3): alias-list parsing.
  - `HardeningTest` (12): chat-screen allowlist, PIN screen still blocked, promo
    codes, multi-line OTPs, bank SMS, finance-label detection.
  - `FormSessionTest` (8): profile field matching, custom fields, secret-field
    refusal, missing-field queue.
  - `AgentToolsTest` (4): agent tools exist, sending and submitting require
    confirmation, `send_message` requires app+contact+message.
  - `BrainModelsTest` (4): chain order, deduplication, caps and shipped defaults.
  - `ExampleUnitTest` (1).
- `:app:lintDebug` passes → **0 errors** (warnings are version-suggestion and
  deprecated status-bar colour noise).
- The Groq brain was previously verified live; the new Groq/Gemini chain and
  Whisper path compile and are unit-tested but still need a live test with the
  user's own free keys on the phone.
- **No runtime test on a physical phone yet.** The only emulator here is x86_64
  and the native models are arm64-only.
- The latest committed batches are `329266c` and `83fcaee`. The current
  uncommitted batch is described below.

### Step-by-step agent batch (this batch, uncommitted)

- **Brain chain (`Brain.kt`)**: Groq `qwen/qwen3.8-27b` → Groq
  `openai/gpt-oss-120b` → Gemini `gemini-2.5-flash` → `gemini-2.5-flash-lite` →
  on-device `needle3.cact`. OpenRouter and Cerebras are disabled and no longer
  offered in the UI. A provider's model chain is tried before moving on.
- **Tool filtering (`ToolRegistry.kt`)**: every command sends only the tools
  whose keywords it matches, plus `ask_user`. Much smaller prompts and better
  tool choice on a 4 GB phone.
- **Rolling history**: `Brain.clearHistory()` runs after every completed task.
  History survives only while an `ask_user` question, a contact choice or a
  `"then"` chain is still open.
- **Device context (`DeviceContext.kt`)**: adds local time, day, battery %,
  charging state and headphone connection to the prompt. No network.
- **Groq Whisper STT (`GroqStt.kt`)**: primary recogniser when a Groq key exists
  and the phone is online. Captured 16 kHz mono PCM is wrapped in an in-memory
  WAV and posted to `whisper-large-v3-turbo`; failure falls back to the phone's
  recogniser, then bundled `whistle.cact`. Settings toggle + status line.
- **Offline VITS voice (`VoiceOutput.kt`)**: Sherpa-ONNX VITS for `en_IN` and
  `ta_IN` loaded by reflection from `filesDir/tts_models/`; Tamil chosen when the
  reply contains Tamil script; rate 0.88; generation-counter cancellation. When
  the optional AAR/models are absent, July uses the phone's female `en-IN` /
  `ta-IN` voice. Sarvam was removed.
- **Floating status pill (`JulyAccessibilityService.kt`)**: Aurora
  `TYPE_ACCESSIBILITY_OVERLAY` pill showing Listening / Thinking / Speaking /
  Awaiting confirmation; hides fully when idle; tapping it stops July.
- **WhatsApp contact resolution (`ContactsHelper.kt` + `Messaging.kt`)**: contacts
  are ranked locally by `ContactsContract`, aliases, `Names.kt` fuzzy scoring and
  (when granted) `CallLog.Calls` frequency/recency. Numbers are normalised to
  E.164 digits (`91` default for 10-digit Indian numbers). July asks before
  opening when two different people match, then opens the exact chat via
  `https://api.whatsapp.com/send?phone=<digits>`; it never scrolls the chat list
  and verifies the title before typing/sending.
- **Safety unchanged**: every `ActionPolicy` check and the Android Keystore
  encryption remain in place. `READ_CALL_LOG` is optional and used only for
  ranking.
- **Tests**: `ContactsRankingTest`, `GroqSttTest`, `ToolRegistrySubsetTest` added.
- **README** updated for the new architecture and privacy model.


### Multi-provider brain, Azure voice, forms and new UI (committed `ef96077`)

> Historical note: Azure was removed and later Sarvam too. Speech is now
> on-device Sherpa-ONNX VITS with the phone voice as fallback. The rest of this
> section still describes the shipped architecture.

- **Free multi-provider brain (`Brain.kt` + `BrainPrompts.kt`)**: OpenRouter →
  Gemini → Groq → Cerebras, automatic fallback on 402/429, auth or network
  failure; one provider at a time. Per-provider preferred order, model ids,
  rolling 8-turn text history, `BrainState` for the UI, `probe()` for the
  **Test** button. Same `ToolRegistry` schema is translated to OpenAI tools and
  Gemini `functionDeclarations`.
- **Unified prompt**: Jarvis tone, English/Tamil/Tanglish, one short spoken
  sentence, one `ask_user` question when a detail is missing, never passwords/
  PINs/OTPs/payments. Profile *labels* only.
- **Encrypted key store (`ApiKeys.kt` + `SecretBox.kt`)**: per-provider
  Keystore AES-GCM alias; legacy `GroqKey` now delegates to it so existing keys
  keep working.
- **Azure neural voice (`NeuralVoice.kt`)**: `en-IN-NeerjaNeural` and
  `ta-IN-PallaviNeural`, SSML with a slightly slower rate, MediaPlayer playback,
  generation-based cancellation, automatic fallback to the phone TTS on any
  failure. Free tier ~500k chars/month.
- **Messaging (`Messaging.kt` + `send_message`)**: WhatsApp/SMS/Telegram deep
  links, plus an accessibility fallback for Instagram, Messenger, Signal and any
  other installed app. Contact disambiguation carries the chosen app through.
- **Forms (`FormSession.kt` + accessibility helpers)**: `open_url`, `read_form`,
  `fill_form`, `submit_form`; local field-to-profile matching, custom fields win,
  company/college never answered with the person's name, secret fields skipped,
  missing fields asked one at a time, submit always confirmed.
- **Profiles (`Profiles.kt`)**: encrypted multi-profile store with label, name,
  phone, email, address and `key=value` extras; values never sent to a model.
- **New tools**: `ask_user`, `send_message`, `open_url`, `read_form`, `fill_form`,
  `submit_form`; `AgentToolsTest` locks their risk levels and required fields.
- **UI rewrite**: “Aurora” palette, bottom navigation with **Home / Chats /
  People / Settings**, gradient hero with live status, provider order card,
  try-saying chips, capability cards, chat bubbles and an activity timeline,
  profile editor dialog, per-provider key/model/test cards, Azure controls,
  permissions, privacy and about. First-run dialog updated.
- **Service integration**: brain fallback to on-device Needle, multi-turn
  `ask_user` history, contact/app routing, full form conversation, Azure TTS in
  `speak()`, `Brain.reset()`/`NeuralVoice.stop()` on destroy.
- **README/TODO** updated; `assembleDebug`, `testDebugUnitTest` (85 tests) and
  `lintDebug` pass.

### Added after the baseline commit

- `assets/protected_packages.txt` + `ProtectedApps.kt` — ~90 extra banking/UPI/
  broker packages, exact and prefix rules, loaded at startup and merged with the
  built-in list. Editable without touching Kotlin.
- Custom PIN / OTP pad detection: password field **or** ≥8 clickable digit
  buttons, combined with "enter pin / passcode / app lock / 4-digit" text.
  Blocked for every tap and every type, not just text entry.
- Notification listener (`JulyNotificationListener`) + `NotificationPolicy`:
  reads recent notifications aloud on request, rejects OTPs, passwords, codes,
  bank alerts and protected packages. Never uploads, edits or dismisses.
- Notification **Yes/No** buttons for pending confirmations, so silent mode
  cannot make July act without visible feedback.
- Contact disambiguation: several matches → "I found A, B. Which one?", accepts
  a name or "the first one"; 20 s timeout.
- New tools: `set_alarm`, `set_timer`, `media_control`, `set_volume`,
  `read_notifications`.
- TTS audio focus (ducks music while July speaks) and automatic microphone
  reconnect with backoff (up to 5 attempts).
- Quick Settings tile (`JulyTileService`) to start/stop July.
- Groq key/network health check in the UI (`GroqHealth`) with a **Test Groq**
  button and specific 401/403/429 messages.
- UI: notification-access onboarding card, "What you can say" card, protected-app
  count, updated activity log.
- Removed dead accessibility helpers (`typeTextForced`, `waitForEditable`,
  `clickOnTextScrolling`, `clickOnTextAfterApp`, `clickDescriptionScrolling`).
- Tests: `ToolRegistryTest`, `NotificationPolicyTest`, `ContactsHelperTest`,
  expanded `ActionPolicyTest`.
- Deleted the stale tracked `gradle/gradle-daemon-jvm.properties`. It made Gradle
  auto-provision a JDK 25 under VS Code's JRE (no `jlink`) even though
  `gradle.properties` pins Android Studio's JBR. It is now gitignored.

### Device-feedback round (aliases, voice, Tamil, long commands, alarms)

- **My people** editor (`MyPeople.kt` + UI card): saved-contact ↔ spoken-name
  aliases, stored locally, e.g. `Sudhar-son | sudharson, sudhar son`.
- Contact matching rewritten (`Names.kt`): normalises case, hyphens, dots and
  accents; exact → prefix → substring → edit-distance; whole-name matches beat
  a shared first name. Handles "sudharson" → "Sudhar-son" and lists every
  "Sai …" when the name is ambiguous.
- WhatsApp now resolves through the alias list and asks **which person** when
  several contacts match, then sends to the chosen one.
- **Voice**: best installed Indian English female voice, network voices when
  available, pitch 1.0, rate 0.96, engine pre-warmed, no more 0.85 crawl.
- **Speech input switch**: Android's recogniser by default (better Indian
  accents, English/Tamil, long sentences), with automatic fallback to Whistle.
  Speech-language setting: English / Tamil / Both.
- **Long commands**: silence window raised from 0.6 s to 0.9 s; max utterance
  from 12 s to 24 s. `CommandSplitter` turns "open X then click Y then send Z"
  into sequential steps, and "him/her" resolves to the chat just opened.
- **Alarms/timers**: `LocalCommands` parses the clock grammar locally (no model
  arithmetic); `startClockIntent` falls back through common OEM clock packages;
  "clock app" resolves to the Clock app.
- Ambiguous app names: two labels within 0.08 → July reads both instead of
  silently picking one; 1–2 character app queries are refused.
- Groq system prompt now understands English, Tamil and Tanglish and is told to
  emit one tool call per step for long commands.
- **Log review fixes (Samsung phone)**: declared
  `com.android.alarm.permission.SET_ALARM` (every alarm was being rejected);
  added `<queries>` for `RecognitionService`, TTS engines, alarm/timer intents
  and clock packages (Android 11+ visibility hid the phone's recogniser);
  prefer Google TTS when installed; retry voice selection until the engine
  publishes its voice list; log speech-engine choice, heard text, tool calls and
  clock-intent failures for easier diagnosis.
- **Short-name guard (`Names.kt`)**: a saved contact literally named `T` or `EB`
  no longer scores against unrelated long words. Previously "call Jawan"
  matched `T`/`EB` through shared letters and July asked which one; regression
  tests in `NamesTest`. Names of three or more letters still match fuzzily.
- **Jarvis manner and pace**: speech rate 0.96 → 0.88; replies phrased calmly
  and briefly ("Very well, sir.", "Connecting you to X, sir.", "Shall I proceed,
  sir?"); Groq prompt keeps the same tone in English and Tamil.
- **Tamil out, not just in**: every reply is checked for Tamil script and the
  TTS language is switched per utterance (Tamil voice when installed, then back
  to Indian English).
- **Automatic transcript**: every recognised phrase (`heard`) and every spoken
  reply (`july`) is written to the local audit log; the home screen's
  **Conversation** card shows them as "You:" / "July:" with a Clear button.

### Hardening / feature-completion round (this batch, uncommitted)

- **Chat allowlist (`ActionPolicy.isChatApp`)**: a chat that literally says
  "send money" and "upi id" no longer trips the two-weak-phrase payment-screen
  heuristic. Secret-entry screens, strong credential phrases and every bank /
  payment package still block. Covered by `HardeningTest`.
- **Encrypted Groq key (`GroqKey.kt`)**: AES-GCM key in Android Keystore; key can
  be typed in the UI, saved, forgotten, and wins over the build-time fallback.
  `GroqHealth.check` now reads the effective key and reports the source.
- **Crash log (`CrashLog.kt`)**: local uncaught-exception log with a UI card,
  Share and Clear. Installed from `JulyApp`.
- **Finance drift check (`ProtectedApps.scanUnknownFinance`)**: at startup, lists
  installed user apps whose labels look financial but are not protected, shows a
  UI warning and logs it. Pure `looksFinancial` is unit-tested.
- **Notification hardening**: promo/coupon codes no longer look like secrets; the
  listener now checks title + `EXTRA_BIG_TEXT` + `EXTRA_TEXT` and joins them for
  multi-line notifications.
- **SMS**: `send_sms` (CONFIRM, multipart, contact or number) and `read_sms`
  (skips OTP/password/bank messages). Both guarded by runtime permission and a
  UI permission card.
- **Calendar & maps**: `create_calendar_event` (insert intent, today/tomorrow,
  duration) and `navigate_to` (`google.navigation:` then `geo:` fallback).
- **System control**: torch and Do Not Disturb switch directly; Wi-Fi, Bluetooth
  and sound open their panels. Media control can open a named app first.
- **Dry run**: speaks the plan and executes nothing.
- **Brief answers**: trims long spoken replies to the first sentence or two.
- **Custom wake phrase**: editable; the last word is the name July matches.
- **Screen-on-only listening**: pauses the mic while the screen is off (battery).
- **Tamil voice and recognition**: Hindi removed at the user's request. July now
  prefers Google's recogniser (better `ta-IN` support), passes
  `EXTRA_LANGUAGE_PREFERENCE`, handles language/network errors without silently
  falling back to the English-only model, and says clearly when a Tamil command
  needs the Groq key. TTS scoring now strongly prefers female voices (Google
  `#female`, Samsung `f00`, known names); the home screen has **English voice** /
  **Tamil voice** buttons that cycle through installed voices and save the last
  one, with a pitch lift if no female Tamil voice is marked.
- **"Do that again"** replays the previous command.
- **On-device follow-up memory**: a follow-up containing it/that/him/there gets
  the last two commands as context before the local model.
- **Accessibility**: ranked click matching (exact > prefix > substring > fuzzy,
  with status-bar penalty), result-row heuristic for `open_search_result`,
  `waitForScreenSettle` between chained steps, WhatsApp send-button/message-text
  waits and benign-dialog dismissal.
- **Widget (`JulyWidgetProvider`)**: home-screen Listen/Stop with live status.
- **Audit retention/export**: 200 entries / 7 days, `exportText()`, Share buttons.
- **Release config**: version 1.3 (code 4), optional `keystore.properties`
  signing, R8 keep rules verified with `assembleRelease`.
- **Tests**: `HardeningTest` (12 new tests).

---

## P0 — verify on the real phone (the only blocking work)

Wireless setup is in `README.md` section 6 ("Install on the phone (wireless
ADB)"). Short version:

```powershell
$adb = 'E:\Android\Sdk\platform-tools\adb.exe'
& $adb pair <phone-ip>:<pairing-port>      # enter the 6-digit code
& $adb connect <phone-ip>:<debug-port>
& $adb devices
& $adb -s <serial> install -r "E:\AndroidProjects\JulyAssistant\AndroidApp\app\build\outputs\apk\debug\app-debug.apk"
& $adb -s <serial> logcat -v time JulyAssistant:V JulyAccessibility:V JulyNotifications:V ProtectedApps:V JulyFinanceWatch:W JulyCrash:E AndroidRuntime:E *:S
```

Then check, in order:

1. **Startup**
   - Grant mic, notifications, contacts, phone.
   - Enable **July Assistant Access**; chip turns on.
   - Model loads (first run takes a few seconds); status becomes Listening.
   - Rotate the phone / lock and unlock: the mic keeps working.
2. **Voice baseline**
   - "open WhatsApp", "open Chrome", "go home", "scroll down", "go back".
   - Read the audit log on screen to confirm what was heard.
3. **Cloud brain and fallback**
   - Add the Groq key and a Google AI Studio key in **Settings → Cloud brain**
     and tap **Test** on each card → "Connected · <model>".
   - Speak one command and confirm the Home **Brain** card shows Groq used first,
     then its second model, then Gemini, then the on-device model.
   - Temporarily replace the Groq key with a wrong value → July must name the
     Groq failure and continue with Gemini, then the on-device model.
   - Enable airplane mode → the command still works via the on-device brain.
   - Ask a general question with the cloud on (e.g. "what is the capital of
     France") and confirm the spoken answer.
4. **WhatsApp**
   - "send a WhatsApp to Amma saying I am late" → July resolves the contact,
     asks to confirm, then opens the exact chat without scrolling the list.
   - A contact only reachable through Search (not in the recent list) still opens
     directly via the number deep link.
   - Two contacts with similar names (e.g. Sai SRM / Sai MGCV) → July asks which
     one before opening WhatsApp.
   - Confirm the chat title check prevents sending to the wrong person.
5. **Calls**
   - "call Amma" → yes/no → dials.
   - Two contacts with the same first name → July asks which one.
   - Incoming call → "answer the call" / "decline the call" on the real OEM
     in-call UI (Samsung package names differ).
6. **Safety, adversarial**
   - Ask July to open any banking app → refused, before any UI interaction.
   - Open a login screen with a password field → "type hello" refused.
   - Open a screen with a digit pad + "Enter PIN" → every tap refused.
   - Say "type 1234 as the UPI pin" → refused.
   - Lock the phone → screen actions refused, "stop" still works.
   - Turn **Speak replies** off → confirmation still appears with Yes/No
     notification buttons.
7. **New tools**
   - "set an alarm for 7:30" → alarm exists in the clock app.
   - "set an alarm for tomorrow 11.30 am" → alarm exists, correct time.
   - "set a timer for 30 seconds" → timer runs.
   - "pause the music" / "play" → media responds.
   - "set volume to 30 percent" → volume changes.
   - Enable notification access, receive a normal message → "read my
     notifications" reads it; an OTP SMS must **not** be read.
8. **Aliases and names**
   - Add `Sudhar-son | sudharson, sudhar son` and say "call Sudharson" /
     "message Sudharson on WhatsApp saying test" → reaches Sudhar-son.
   - Save three contacts `Sai SRM`, `Sai MGCV`, `Sai CARE`; say "call Sai" →
     July lists all three; answer "Sai MGCV" and "the second one".
   - Say a name with a Tamil pronunciation and confirm the alias still matches.
   - Save short contacts `T` and `EB`, then say "call Jawan" → July must dial
     Jawan and **not** offer T or EB.
9. **Voice and language**
   - First sentence is not slow (engine pre-warmed).
   - Voice is female and the pace stays even between prompts, and slower than
     the old build (Jarvis pace).
   - Switch Speech language → Tamil, say a simple Tamil command with the cloud
     on; July must **speak** the Tamil reply in Tamil.
   - Switch to Both and mix Tamil + English in one sentence.
   - Turn **Groq Whisper** off → the phone's recogniser drives the mic; turn
     **Phone speech recognition** off too → Whistle drives it.
   - Enable Whisper with the key and mobile data, speak a Tanglish sentence →
     the audit log must show the accurate Whisper transcript.
   - The **Chats** tab shows the last exchanges as bubbles without anything
     being typed.
10. **Long commands**
    - One breath: "go to WhatsApp and send Krishna saying I will be late on
      Monday" → opens the chat and sends.
    - Chained: "open WhatsApp then click Krishna then send him I am late" →
      each step runs, "him" resolves to Krishna.
    - Confirm a message containing "and" is not split.
11. **Quick Settings tile and widget** start/stop mirrors the app buttons; the
    widget status line updates.
12. **SMS, calendar, maps, system**
    - Tap **Allow SMS tools**, then "text Krishna saying I am on my way" → July
      confirms, then sends; check the phone's Messages app.
    - "read my messages" → normal messages read; an OTP/bank SMS must be skipped.
    - "add a meeting to my calendar tomorrow at 4 pm" → calendar insert screen
      pre-filled with the right time.
    - "navigate to the nearest petrol pump" → Maps navigation starts.
    - "turn on the torch" / "turn on Do Not Disturb" → switches; DND asks for
      policy access the first time.
    - "open Wi-Fi settings" → panel opens.
13. **Dry run, wake phrase, brief answers**
    - Turn **Dry run** on → "open WhatsApp" describes the action and changes
      nothing.
    - Set the wake phrase to "hey jarvis" → "jarvis, open Chrome" wakes; plain
      "open Chrome" is ignored while the wake gate is on.
    - Turn **Brief answers** on and ask a general question → reply is one or two
      sentences.
14. **Tamil speech and female voices**
    - Install **Speech Services by Google** and its Tamil + English (India)
      voice data.
    - Choose **Tamil**; the log should say `Recogniser service=Google`.
    - Say a Tamil command with the cloud on → July answers in Tamil.
    - In **Settings → Voice**, tap **Next Tamil voice** repeatedly; confirm one
      is female and that the choice persists after restarting the service.
    - Turn the cloud brain off and say a Tamil command → July must explain that
      Tamil needs a cloud key (not fail silently).
    - Also confirm the English voice is female via **Next English voice**.
15. **On-device neural voice**
    - With the Sherpa-ONNX AAR and VITS models added, **Settings → Voice** shows
      "Ready · English India and Tamil".
    - Tap **Test English** and **Test Tamil**; both must sound natural and
      female, and play without a network.
    - Ask a question that returns Tamil script → the Tamil model speaks it.
    - Remove or rename a model folder → July must fall back to the phone voice
      and say so in the status line, never go silent or crash.
    - Start a long reply, then speak again while it is playing → the old audio
      stops immediately (generation counter).
    - Tap the floating pill while July is speaking → speech stops at once.
    - With no AAR/models at all, the phone's female `en-IN` / `ta-IN` voice is
      used and **Test English** / **Test Tamil** still play.
16. **Messaging across apps**
    - "message Krishna on WhatsApp saying …" → confirm → correct chat.
    - "send an SMS to Krishna saying …" → confirm → Messages.
    - "send a Telegram message to Krishna saying …" → deep link or UI fallback.
    - "send an Instagram message to Krishna saying …" → UI fallback searches the
      contact and presses Send.
    - Two contacts named Sai → July asks which one and keeps the chosen app.
17. **Profiles and forms**
    - Create two profiles in **People** (e.g. "Drew" and "Office") with extra
      fields such as `company=July Labs`.
    - Open a shared Google Form link, say "fill this form" → July asks which
      profile, fills name/phone/email/address/company, asks only for missing
      fields, then asks to submit; say yes and confirm the response arrived.
    - A field labelled "Company" must never be filled with the person's name.
    - A Password/OTP/Card field must never be filled or asked for.
    - Say "no" to the submit question → the form is left untouched.
18. **App shell**
    - Switch between **Home / Chats / People / Settings**; each section scrolls
      and survives rotation.
    - Chats → activity timeline shows tool calls, confirmations and failures;
      Share exports the transcript.
    - Settings → every provider card, permission row and voice control responds.
19. **Crash and finance cards**
    - The crash card is hidden when there is no crash; if the app ever dies, the
      next launch shows the trace and Share works.
    - The finance card lists only lookalike apps you actually have installed; it
      must not list WhatsApp or the gallery.

**Acceptance:** every item above works twice in a row without restarting the
service, and all safety refusals reproduce.

Record failures in logcat with the tag and the exact spoken phrase; that alone
usually identifies whether the problem is transcription, tool choice, policy, or
accessibility timing.

---

## P1 — safety hardening still open

1. **OEM call UI** — verify `Answer`/`Decline`/`End call` descriptions on the
   actual phone; add labels per OEM if needed.
2. ~~Ambiguous app resolution~~ — done: two close labels are read aloud, and
   queries shorter than 3 characters are refused.
3. ~~Groq key storage~~ — done: `GroqKey` stores an AES-GCM-encrypted key under
   an Android Keystore key, editable in the UI; the compiled key remains only as
   a development fallback. Still never share an APK built with a compiled key.
4. **Prompt injection** — screen text is only used locally today. If it is ever
   sent to a cloud provider, delimit and label it as untrusted data first.
5. ~~Per-app policy profiles~~ — done: `ActionPolicy.isChatApp` lets a narrow set
   of messaging packages skip only the two-weak-phrase screen heuristic. Banks,
   password fields, PIN pads and strong credential phrases still block.
6. ~~Notification redaction edge cases~~ — done in code (promo/coupon exclusion,
   `BIG_TEXT` + short text joined and checked); still verify with real promo and
   OTP notifications on the phone.
7. **Confirmation timeouts** — 20 s is a guess; check how it feels in real use
   and whether the notification buttons disappear cleanly.
8. ~~Protected list drift~~ — partly done: `ProtectedApps.scanUnknownFinance`
   lists installed finance-looking apps that are not protected and the UI warns
   about them. Adding them to `protected_packages.txt` is still manual.

---

## P1 — reliability still open

9. ~~WhatsApp state machine~~ — done in code: fixed sleeps replaced with
   `waitForMessageText` / `waitForSendButton` / `waitForPackage` /
   `dismissWhatsAppDialogs`. Still verify groups, archived chats and
   disappearing-message dialogs on the phone.
10. ~~Click disambiguation~~ — done: ranked matching (exact > prefix > substring
    > fuzzy, clickable bonus, status-bar penalty) and the screen-settle wait.
11. ~~Search results~~ — done: `collectResultRows` picks body rows by container
    and vertical position instead of "longest text".
12. **Wake word** — custom wake phrase and a real "Hearing you…" indicator are
    done. A dedicated KWS model (Porcupine/openWakeWord) and press-to-talk are
    still open; regex can still wake on "in July".
13. **Battery/lifecycle** — "listen only while screen is on" is implemented, but
    profile a one-hour session and check Bluetooth headsets and audio focus
    stolen by calls.
14. **Auto-start on boot** — blocked by Android 14+ rules for
    `FOREGROUND_SERVICE_TYPE_MICROPHONE` from `BOOT_COMPLETED`; the tile and the
    new widget are the user-visible launch paths.
15. ~~Onboarding~~ — done: first-run card explains the accessibility permission,
    what July can do, and the privacy model.

---

## P2 — features that make it feel complete

16. ~~SMS send/read~~ — done: `send_sms` (CONFIRM) and `read_sms` (code/bank
    filtering), with a runtime-permission card.
17. ~~Calendar events and reminders~~ — done: `create_calendar_event` insert
    intent. (True background reminders with alarms still need a separate design.)
18. ~~Maps~~ — done: `navigate_to` via `google.navigation:` / `geo:`.
19. ~~Media app targets~~ — done: `media_control` accepts an `app`.
20. ~~Settings shortcuts~~ — done: torch and DND switch directly; Wi-Fi,
    Bluetooth and sound panels open. Torch uses the camera2 torch API rather than
    a CAMERA permission.
21. ~~Multi-step with verification~~ — partly done: each chained step waits for
    the screen to settle. Verifying a specific end state (e.g. "first result
    playing") is still open.
22. ~~Conversation memory for the on-device brain~~ — done: last two commands are
    prepended when the follow-up contains it/that/him/there/again.
23. ~~Hindi/Hinglish TTS~~ — removed per the user: the app is English + Tamil
    only. Female Tamil voice selection and a voice-cycling test button are part
    of the current batch.
24. ~~Home-screen widget~~ — done: `JulyWidgetProvider` Listen/Stop + status.
25. ~~Custom wake phrase~~ — done.
26. ~~Verbosity setting~~ — done: **Brief answers**.
27. ~~Dry-run mode~~ — done.

---

## P2 — quality

28. Instrumented tests on the real device (Compose UI + accessibility helpers).
29. ~~Release build~~ — done: `assembleRelease` succeeds with R8 and keep rules;
    version 1.3 / code 4. Signing is optional via `keystore.properties`; without
    it the release APK is unsigned. Verify the models still load after shrinking
    on the phone.
30. ~~Local crash log file~~ — done: `CrashLog` + UI card with Share/Clear.
31. ~~Audit log retention/export~~ — done: 200 entries, 7-day retention, manual
    Share export.
32. Move remaining UI strings to `strings.xml`; add localisation.
33. ~~Accessibility package allowlist review~~ — partly done: the static list was
    expanded (Maps, calendar, music, messaging) and the dynamic `allowPackage`
    path is documented in `ActionPolicy`/the README. Re-review after adding a new
    tool.
34. Profile memory and battery during a long listening session.

---

## P3 — longer term

35. Fine-tune or replace the on-device model for intent accuracy.
36. A fully offline flavor without the `INTERNET` permission.
37. Declarative per-app "skills" (JSON/YAML) instead of hand-written code.
38. Wear OS companion.
39. Opt-in root-only advanced actions (never default).
40. Semantic search over the local audit log.

---

## Safety invariants — do not regress

- Never type into `isPassword` / password input types.
- Never tap or type on a secret-entry screen (password field or digit pad plus
  PIN/passcode text).
- Never open or interact with a protected package (built-in list, name
  fragments, or `protected_packages.txt`).
- Never tap `pay`, `pay now`, `transfer`, `send money`, `place order`,
  `checkout`, `add beneficiary`, `scan QR`, or a `pay ₹…` label.
- Every `send_whatsapp_message`, `send_sms` and `call_contact` must be confirmed.
- Payment/credential screens must be detected from visible text before any tap
  or type. The chat-app allowlist may skip only the two-weak-phrase heuristic,
  never a password field, PIN pad, strong credential phrase or protected package.
- Never read aloud a notification or SMS that looks like a code, password, bank
  alert or credential. Rejected notifications never enter the in-memory list.
- Actions are refused while the device is locked (except answering/declining a
  call).
- The LLM is never trusted; `ActionPolicy` and `NotificationPolicy` are the
  authority.
- Audit, settings, notification text and the protected list stay local; no
  screen content, audio, profile value or notification text goes to a cloud
  provider.
- Form fields that look like a password, PIN, OTP, card, bank/account number or
  captcha are never filled and never asked for.
- Profile values are written only by local code after field matching; they are
  never placed in a prompt, log or spoken reply.

---

## Handoff notes

- **Add a tool:** `ToolRegistry.ALL` → `executeAction` → any dynamic risk in
  `evaluate` → accessibility primitive if needed. Then add a `describe` entry.
  If it needs a runtime permission, add the manifest entry, a UI card request,
  and a `hasPermission` check in the service.
- **SMS/calendar/maps/system:** `sendSms`/`readSms`/`createCalendarEvent`/
  `navigateTo`/`systemControl` in `AssistantService`; SMS redaction lives in
  `NotificationPolicy.isSensitiveMessage`. System panels use `Settings.Panel`;
  torch uses `CameraManager.setTorchMode`.
- **Keys:** `ApiKeys.get(id)` is the only place an effective key should be read;
  `ApiKeys.save/clear/source` power the UI. Never log a key value. `GroqKey` is
  only a legacy facade.
- **Brain:** `Brain.complete()` returns a `BrainReply` or null; add a provider in
  the `providers` map and its model setting in `AppSettings`. Prompts live in
  `BrainPrompts.kt`. `ToolRegistry.subsetFor` decides which tools each command
  sees; `Brain.clearHistory()` is called from `afterCommand`.
- **Profiles/forms:** `Profiles` (encrypted store) → `FormSession.plan` →
  `JulyAccessibilityService.formFields/fillFormField/clickSubmitForm`. Keep
  secret-field blocking in `FormMatching`.
- **Dry run / brief / wake phrase / screen-on:** `AppSettings` + the checks in
  `handleResponse`, `speak`, `wakePattern` and `micPaused`.
- **Widget:** `JulyWidgetProvider.refresh` is called when the service starts and
  stops; the layout is `res/layout/widget_july.xml`.
- **Audit export:** `AuditLog.exportText()` feeds the Share buttons; retention is
  in `AuditLog.init`.
- **Add a safety rule:** `ActionPolicy.kt` (actions) or `NotificationPolicy.kt`
  (notification text). Both are pure Kotlin and unit-tested — keep them free of
  Android types so tests stay fast.
- **Add a protected app:** append a package (or `prefix.*`) to
  `app/src/main/assets/protected_packages.txt`; no code change.
- **Conversation state:** `AssistantService.handleVoiceInput` (contact choice →
  confirmation → wake gate → command), `handleResponse` (risk/confirm),
  `runCalls`/`executeAction`.
- **Multi-step:** `CommandSplitter.split` → `queuedSteps` → `runNextStep`;
  `afterCommand` keeps `lastOpenedPkg`/`lastContactName` alive between steps.
- **Names:** `Names.kt` (pure scoring), `MyPeople.kt` (alias text),
  `ContactsHelper.findAll` (fuzzy scan), `resolveContacts` in the service.
- **Clock commands:** `LocalCommands.kt` runs before the model; edit the regex
  there, not the prompt.
- **Speech input:** `startListeningSource` prefers Groq Whisper (`GroqStt`), then
  Android `SpeechRecognizer` (`buildRecognizerIntent`), then the bundled Whistle
  loop (`runCaptureSession`).
- **Voice output:** `VoiceOutput.kt` is the reflection bridge to Sherpa-ONNX VITS
  (`filesDir/tts_models/en_IN`, `ta_IN`); `AssistantService.speak` falls back to
  the phone voice. Tweak `AssistantService.voiceScore` for OEM voice choices.
- **UI state:** `AssistantState` flows; the service updates them.
- **Build:** set `JAVA_HOME` to `E:\Android\Android Studio\jbr` and keep
  `AndroidApp/gradle/gradle-daemon-jvm.properties` deleted (gitignored).
- **Models:** `needle3.cact` (text/tools), `whistle.cact` (speech), arm64 only.
- **Do not commit** `local.properties` (development Groq key) or `.venv/`.
- **Before calling it done:** `assembleDebug`, `testDebugUnitTest`,
  `lintDebug`, and the P0 checklist on a phone.

---

## Known sharp edges

- `isAwake` is set from the wake-word setting at model load; toggling the
  setting while running only takes full effect after the next command.
- `readScreenTexts` drops strings shorter than 15 characters, so very short UI
  choices may not be read aloud.
- The on-device brain can return no tool call for unusual phrasing; a cloud
  provider is more reliable but needs network.
- `set_volume` cannot change ringer state under Do Not Disturb; the volume
  change silently does nothing on some OEMs.
- Notification access must be re-granted if the app is reinstalled or the
  permission is revoked; the UI shows the card again when that happens.
- The in-call UI package and button labels vary by OEM; verify on the phone.
- Android's speech service may need data or a downloaded offline pack, and some
  OEMs do not offer Tamil. The app falls back to English-only Whistle after
  repeated failures (and flips the setting off).
- Groq Whisper needs a key and network; offline it falls back automatically. The
  offline VITS voice stays silent until the optional Sherpa-ONNX AAR is in
  `app/libs/` and the `en_IN` / `ta_IN` model folders exist under
  `filesDir/tts_models/`; until then the phone's female voice is used.
- The bundled speech model is English-only; Tamil correctness depends on the
  phone recogniser plus a cloud provider.
- Fuzzy contact matching is deliberately generous; if a wrong person appears,
  add the exact spelling as an alias in **People** rather than lowering the
  threshold.
- Native models are x86-incompatible; do not try the default emulator.
- SMS delivery is fire-and-forget; there is no delivery report. Bank/OTP SMS is
  skipped by keyword/finance heuristics, not by sender verification.
- Do Not Disturb needs notification-policy access; the first request opens the
  system setting and the action then fails until the user grants it.
- Calendar inserts open the OEM calendar's insert screen; some calendars still
  require a manual Save tap.
- If a Keystore entry is invalidated (device reset, key rotation), the stored
  key fails to decrypt; July logs it and falls back to the compiled key or
  on-device brain. Paste the key again to recover.
- The finance drift scan runs at app start only; install a new finance app and
  reopen July (or restart) to see the warning.
