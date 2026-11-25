# July Assistant — TODO / handoff

Working backlog plus the handoff guide. Read `README.md` for architecture and
build/install steps (section 7 covers **wireless ADB**).

Legend: **P0** must happen before daily use · **P1** important · **P2** nice to
have · **P3** later.

---

## Current state (verified in this workspace)

- `:app:assembleDebug` passes → `AndroidApp/app/build/outputs/apk/debug/app-debug.apk` (~66 MB).
- `:app:testDebugUnitTest` passes → **62 tests**, 0 failures.
  - `ActionPolicyTest` (17): package blocks, password/OTP/PIN pads, click/type risk.
  - `ToolRegistryTest` (9): unique names, required fields exist, schemas valid, risk tiers.
  - `NotificationPolicyTest` (9): OTP/password/bank redaction, false-positive guards.
  - `ContactsHelperTest` (5): ambiguous contact picking.
  - `NamesTest` (8): hyphen/case/initial normalisation and fuzzy scoring.
  - `LocalCommandsTest` (6): alarm/timer grammar without the model.
  - `CommandSplitterTest` (4): "then" chains keep message bodies intact.
  - `MyPeopleTest` (3): alias-list parsing.
  - `ExampleUnitTest` (1).
- `:app:lintDebug` passes → **0 errors** (warnings are version-suggestion noise).
- Groq `openai/gpt-oss-120b` was verified live: correct tool calls for "message
  Krishna on WhatsApp saying I will be late", correct refusal for "type 1234 as
  the UPI pin".
- **No runtime test on a physical phone yet.** The only emulator here is x86_64
  and the native models are arm64-only.
- Baseline commit `e3a161b`; the features below are in the working tree on top
  of it. Commit them before handing the project to someone else.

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
& $adb -s <serial> logcat -v time JulyAssistant:V JulyAccessibility:V JulyNotifications:V ProtectedApps:V AndroidRuntime:E *:S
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
3. **Groq path**
   - Tap **Test Groq** → "Connection OK".
   - Enable airplane mode → command still works via the on-device brain.
   - Ask a general question with cloud on (e.g. "what is the capital of France")
     and confirm the spoken answer.
4. **WhatsApp**
   - Existing chat on the home list.
   - Contact only reachable through Search.
   - Emoji/oddly-spelled contact name.
   - Confirm the chat title check does not send to the wrong person.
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
   - Switch Speech language → Tamil, say a simple Tamil command with Groq on;
     July must **speak** the Tamil reply in Tamil.
   - Switch to Both and mix Tamil + English in one sentence.
   - Turn Phone speech recognition off → Whistle drives the mic again.
   - The home screen **Conversation** card shows the last "You:" and "July:"
     lines without anything being typed.
10. **Long commands**
    - One breath: "go to WhatsApp and send Krishna saying I will be late on
      Monday" → opens the chat and sends.
    - Chained: "open WhatsApp then click Krishna then send him I am late" →
      each step runs, "him" resolves to Krishna.
    - Confirm a message containing "and" is not split.
11. **Quick Settings tile** start/stop mirrors the app buttons.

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
3. **Groq key storage** — the key is compiled into `BuildConfig` and extractable
   from the APK. Move to an encrypted preference entered in the UI, or accept
   and document the personal-device risk. **Never share the APK.**
4. **Prompt injection** — screen text is only used locally today. If it is ever
   sent to Groq, delimit and label it as untrusted data first.
5. **Per-app policy profiles** — a chat that literally says "send money" and
   "upi id" can trip the two-phrase screen check and block a normal tap. Add a
   narrow allowlist for the chat list of messaging apps, never for banks.
6. **Notification redaction edge cases** — test promo notifications with 6-digit
   coupon codes, and multi-line notifications where the code is in `BIG_TEXT`.
7. **Confirmation timeouts** — 20 s is a guess; check how it feels in real use
   and whether the notification buttons disappear cleanly.
8. **Protected list drift** — `protected_packages.txt` is manual. Re-check the
   list when installing a new financial app, and consider reading installed
   packages at startup to warn about unknown finance apps.

---

## P1 — reliability still open

9. **WhatsApp state machine** — replace remaining `Thread.sleep` calls with
   waits on the message box/send button; handle "Message yourself", groups,
   archived chats and disappearing-message dialogs.
10. **Click disambiguation** — rank by exact text > view id > bounds; avoid
    status-bar/notification rows; optionally verify the screen changed.
11. **Search results** — `open_search_result` uses "longest text"; replace with
    a result-container heuristic on Chrome and YouTube.
12. **Wake word** — regex on the transcript wakes on "in July" and misses quiet
    speech. Options: a small KWS model (Porcupine/openWakeWord) or push-to-talk.
    Also add a visible listening indicator tied to the real audio state.
13. **Battery/lifecycle** — test a one-hour listening session and measure drain;
    handle Bluetooth headsets and audio focus stolen by calls; consider
    "listen only while screen on".
14. **Auto-start on boot** — blocked by Android 14+ rules for
    `FOREGROUND_SERVICE_TYPE_MICROPHONE` from `BOOT_COMPLETED`; needs a
    user-visible launch path instead (tile, widget, notification).
15. **Onboarding** — first-run explanation of the accessibility permission in
    plain words, plus a short privacy summary.

---

## P2 — features that make it feel complete

16. SMS send/read (needs `SEND_SMS`, treat like WhatsApp with confirmation).
17. Alarms/timers are done; add calendar events and reminders.
18. Maps: "navigate home", "petrol pump nearby" via `geo:` / Maps intents.
19. Media: explicit app targets (Spotify/YouTube Music) in addition to media keys.
20. Settings shortcuts: Wi-Fi panel, Bluetooth, DND, torch (torch needs CAMERA
    permission — decide whether that trade is acceptable).
21. Multi-step commands with verification between steps ("open YouTube, search
    X, play the first result").
22. Conversation memory for the on-device brain (Groq already keeps 3 turns).
23. Hindi/Hinglish speech and bilingual TTS; language picker in settings.
24. Home-screen widget in addition to the tile.
25. Custom wake phrase.
26. Verbosity setting (short vs full spoken confirmations).
27. "Dry-run" mode: speak what July *would* do without touching the screen.

---

## P2 — quality

28. Instrumented tests on the real device (Compose UI + accessibility helpers).
29. Release build: keystore, R8, keep rules for `NeedleBridge`, verify the models
    still load after shrinking.
30. Local crash log file (no cloud SDK).
31. Audit log retention/export settings.
32. Move remaining UI strings to `strings.xml`; add localisation.
33. Review the accessibility package allowlist (`accessibility_service_config.xml`)
    against the dynamic `allowPackage` behaviour and document the boundary.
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
- Every `send_whatsapp_message` and `call_contact` must be confirmed.
- Payment/credential screens must be detected from visible text before any tap
  or type.
- Never read aloud a notification that looks like a code, password, or bank
  alert. Rejected notifications never enter the in-memory list.
- Actions are refused while the device is locked (except answering/declining a
  call).
- The LLM is never trusted; `ActionPolicy` and `NotificationPolicy` are the
  authority.
- Audit, settings, notification text and the protected list stay local; no
  screen content, audio or notification text goes to Groq.

---

## Handoff notes

- **Add a tool:** `ToolRegistry.ALL` → `executeAction` → any dynamic risk in
  `evaluate` → accessibility primitive if needed. Then add a `describe` entry.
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
- **Speech input:** `startListeningSource` picks Android `SpeechRecognizer`
  (`buildRecognizerIntent`) or the bundled Whistle loop (`runCaptureSession`).
- **Voice:** `AssistantService.applyVoice` scores `tts.voices`; tweak
  `voiceScore` for other OEMs/engines.
- **UI state:** `AssistantState` flows; the service updates them.
- **Build:** set `JAVA_HOME` to `E:\Android\Android Studio\jbr` and keep
  `AndroidApp/gradle/gradle-daemon-jvm.properties` deleted (gitignored).
- **Models:** `needle3.cact` (text/tools), `whistle.cact` (speech), arm64 only.
- **Do not commit** `local.properties` (Groq key) or `.venv/`.
- **Before calling it done:** `assembleDebug`, `testDebugUnitTest`,
  `lintDebug`, and the P0 checklist on a phone.

---

## Known sharp edges

- `isAwake` is set from the wake-word setting at model load; toggling the
  setting while running only takes full effect after the next command.
- `readScreenTexts` drops strings shorter than 15 characters, so very short UI
  choices may not be read aloud.
- The on-device brain can return no tool call for unusual phrasing; Groq is more
  reliable but needs network.
- `set_volume` cannot change ringer state under Do Not Disturb; the volume
  change silently does nothing on some OEMs.
- Notification access must be re-granted if the app is reinstalled or the
  permission is revoked; the UI shows the card again when that happens.
- The in-call UI package and button labels vary by OEM; verify on the phone.
- Android's speech service may need data or a downloaded offline pack, and some
  OEMs do not offer Tamil. The app falls back to English-only Whistle after
  repeated failures (and flips the setting off).
- The Whisper-style bundled model is English-only; Tamil correctness depends on
  the phone recogniser plus Groq.
- Fuzzy contact matching is deliberately generous; if a wrong person appears,
  add the exact spelling as an alias in **My people** rather than lowering the
  threshold.
- Native models are x86-incompatible; do not try the default emulator.
