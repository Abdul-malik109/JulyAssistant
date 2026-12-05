# July Assistant

July is a personal Android voice assistant that runs on one phone. You speak, Groq
Whisper (or the phone's recogniser, or the bundled offline model) transcribes,
and a free cloud brain (Groq `qwen3.8-27b` → Groq `gpt-oss-120b` → Gemini
`2.5-flash` → Gemini `2.5-flash-lite` → on-device `needle3.cact`) decides what to
do. July then uses Android's Accessibility Service to tap, type, open apps, send
messages on WhatsApp/SMS/Instagram/Telegram, fill forms, search, and place
calls. It speaks with a natural female Indian English/Tamil voice generated on
the phone (Sherpa-ONNX VITS, with the phone's own female voice as a fallback). It
is built to be useful while refusing the things that must never be automated:
passwords, PINs, OTPs, banking apps and payment buttons.

> **Status:** the code compiles, **106 unit tests pass**, Android lint passes with
> no errors, and the debug APK builds at
> `AndroidApp/app/build/outputs/apk/debug/app-debug.apk` (~64 MB), version 1.3 (4).
> Everything is designed around **free tiers only** — no paid plan, no card, no
> overage. It has not yet been runtime-tested on a physical phone in this
> workspace (no device was attached, and the only emulator is x86_64 while the
> native model is arm64-only). See `TODO.md` for the exact verification checklist
> and section 6 for wireless install steps.

---

## 1. What works today

| Area | Implemented |
|---|---|
| Speech input | Three engines: Groq `whisper-large-v3-turbo` when a key exists and the phone is online, then Android's speech recogniser (Indian accents, English/Tamil), then the bundled offline `whistle.cact` model. Falls back automatically at every step |
| Wake word | Optional `"Hey July"` gate (regex variants) plus command-verb wake (`open`, `click`, `send`, `call`, `search`, …); can be turned off for always-listening |
| Intent brain | Free multi-provider brain (`Brain.kt`): Groq (`qwen/qwen3.8-27b`, then `openai/gpt-oss-120b`), Google Gemini (`gemini-2.5-flash`, then `gemini-2.5-flash-lite`), tried in order with automatic fallback; then the on-device `needle3.cact` model. Understands English, Tamil and Tanglish. Each turn sends only the tools relevant to that command |
| Speech output | On-device female Indian English and Tamil from Sherpa-ONNX VITS (`filesDir/tts_models/en_IN` and `ta_IN`), with the phone's own female `en-IN`/`ta-IN` voice as an automatic fallback. Jarvis pace, calm "sir" manner, muteable, stale audio cancelled by a generation counter |
| Phone control | Open any installed app, tap text, type text, back, home, scroll, read screen; asks when two installed apps score almost the same |
| Messaging | One `send_message` tool for WhatsApp, SMS, Instagram, Telegram, Signal, Messenger and other installed apps. Contacts are resolved locally and ranked with the user's aliases, fuzzy names and recent call frequency before any app opens; WhatsApp then uses a direct `send?phone=` link and verifies the chat before typing. Always confirmed |
| Forms | `open_url` opens a shared link, `read_form` lists visible fields, `fill_form` fills from an encrypted local profile, `submit_form` clicks Submit after confirmation. Secret-looking fields are never filled or asked for |
| Profiles | Encrypted multi-profile store (label, name, phone, email, address, unlimited custom `key=value` fields). Only profile *labels* ever reach a model; values stay on the phone |
| Contacts | Your own "My people" alias list (`Sudhar-son \| sudharson, sudhar son`), fuzzy matching that ignores hyphens/case/accents, and a spoken "which one?" list when several contacts share a name (Sai SRM / Sai MGCV / Sai CARE). One- and two-letter saved names never match unrelated long words |
| Calls | Contact lookup with ambiguity prompt, `ACTION_CALL` (or `ACTION_DIAL` if permission denied), answer/decline via Accessibility on the in-call UI |
| Clock | Alarms and timers parsed locally (no model arithmetic) and set through the system clock app, with explicit OEM clock-package fallbacks |
| Calendar & maps | `create_calendar_event` opens the calendar's insert screen with title/time/duration pre-filled; `navigate_to` starts Google Maps navigation (or a `geo:` fallback) |
| System | Torch and Do Not Disturb switch directly; Wi-Fi, Bluetooth and sound panels open on request; media keys; per-stream volume |
| Multi-step | Long commands are split ("open WhatsApp **then** click Krishna **then** send him …"), and "him/her" resolves to the chat just opened; waits for the screen to settle between steps |
| Media & volume | Play/pause/next/previous via media keys, optionally opening a named app first; set music/ring/alarm volume by percentage |
| Notifications | Optional notification access reads recent notifications aloud, with automatic redaction of OTPs, passwords, banking alerts, short bare codes, promo-coupon false positives and multi-line `BIG_TEXT` bodies |
| Search | Google search and YouTube search, plus opening an nth result (result-row heuristic skips toolbars) |
| Safety | Central `ActionPolicy`, sensitive-package blocking (built-in + asset list), password-field refusal, PIN-pad/OTP screen detection, payment-screen detection, destructive-action confirmation, locked-device blocking, notification Yes/No buttons, audit log, chat-app allowlist that still keeps banks and secret screens blocked |
| Privacy tooling | Every provider key typed in the UI and encrypted with a per-provider Android Keystore AES-GCM alias; profiles and the alias list encrypted the same way; local crash log; finance-app drift scan. Only the recognised command text is ever sent to a model |
| UI | "Aurora" theme and bottom-navigation app shell: **Home** (live status, hero, brain order, try-saying chips, capabilities, recent conversation), **Chats** (bubbles + activity timeline, share/clear), **People** (profiles editor + name aliases), **Settings** (Groq/Gemini keys and model chains, on-device voice, Whisper, speech, behaviour, permissions, privacy, about). Plus a Quick Settings tile and widget |
| Widget | Home-screen widget with **Listen** / **Stop** and a live status line |
| Floating pill | An Aurora accessibility overlay shows Listening / Thinking / Speaking / Awaiting confirmation in the corner, hides completely when idle, and stops July when tapped |
| Settings | Cloud brain on/off and preferred provider, Groq model chain, Gemini model chain, per-provider API key + connection test, on-device voice toggle/tests, Groq Whisper toggle, phone speech recognition, speech language (English / Tamil / English + Tamil), wake phrase (custom), calls, speak replies, brief answers, dry run, listen-only-screen-on, permissions, SMS tools, privacy controls |
| Logging | Local-only rolling audit log (200 entries, 7-day retention) that automatically records every recognised phrase and every spoken reply, with manual Share export; no uploads |

---

## 2. Architecture

```
                       ┌────────────────────────────────────────────┐
                       │                MainActivity                │
                       │  status • settings • audit • permissions   │
                       └──────────────────────┬─────────────────────┘
                                              │ starts / stops
                                              ▼
┌──────────────┐   PCM    ┌───────────────────────────────────────────┐
│  Microphone  │─────────▶│            AssistantService               │
│ AudioRecord  │          │  VAD → transcribe → wake gate → intent    │
└──────────────┘          │  → ActionPolicy → execute → TTS           │
                          └───────┬───────────────────────┬───────────┘
                                  │                       │
                    ┌─────────────▼──────────┐   ┌────────▼─────────────┐
                    │   Needle (on-device)   │   │  Cloud brain (2)     │
                    │ needle3.cact (tools)   │   │ Groq · Gemini        │
                    │ whistle.cact (speech)  │   │ automatic fallback   │
                    └─────────────┬──────────┘   └────────┬─────────────┘
                                  │ JSON tool calls       │
                                  └───────────┬───────────┘
                                              ▼
                                  ┌───────────────────────┐
                                  │  ToolRegistry +       │
                                  │  ActionPolicy         │
                                  │  AUTO/CONFIRM/BLOCK   │
                                  └───────────┬───────────┘
                                              ▼
                                  ┌───────────────────────┐
                                  │ JulyAccessibilityService │
                                  │ tap • type • scroll • read │
                                  └───────────┬───────────┘
                                              ▼
                                  ┌───────────────────────┐
                                  │  Apps / dialer / UI   │
                                  └───────────────────────┘
```

### Voice pipeline

1. `AudioRecord` with `VOICE_RECOGNITION` source, 16 kHz, mono, 20 ms frames.
2. Adaptive noise floor; a segment starts after two loud frames and ends after
   600 ms of quiet (or a hard cap).
3. The segment is wrapped in an in-memory WAV and sent to Groq
   `whisper-large-v3-turbo` when a key exists and the phone is online. On any
   failure (no key, offline, 429, server error) the same PCM goes to
   `NeedleBridge.nativeTranscribe(...)` with keyword biasing (`Hey July`, app
   names, `Call`, `Message`, `Search`, `Play`, `Open`).
4. Transcription text is lowercased and passed to `handleVoiceInput`.
5. While TTS is speaking, capture frames are discarded so July does not hear
   itself.

### The brains

- **Cloud brain (`Brain.kt`)** — one interface over two free providers. July
  tries the user's preferred provider first (or Groq → Gemini in Auto), and on a
  429, auth failure or network error silently moves to the next `BrainResult`.
  Only the recognised command text, a short rolling history and a tiny local
  device line (time, battery, charging, headphones) are sent; profile values,
  contacts, screen text and audio never are.
  - Groq accepts a **chain of model ids** (one per line): `qwen/qwen3.8-27b`
    first, then `openai/gpt-oss-120b`. The same free Groq key also powers
    Whisper speech recognition.
  - Gemini uses a **chain of model ids** too, tried in order
    (`gemini-2.5-flash`, `gemini-2.5-flash-lite` by default). It needs a Google
    AI Studio key; a Groq key will not work on this endpoint.
  - Both use the OpenAI chat-completions shape for Groq and
    `systemInstruction` + `functionDeclarations` for Gemini. Each turn receives
    only the tools relevant to that command (plus `ask_user`), which keeps the
    prompt small on a 4 GB phone and makes small models choose better.
  - `BrainState` exposes the last provider, the attempt chain and the failure
    kind for the UI; `Brain.probe()` powers the per-provider **Test** button.
  - The rolling history is cleared after every completed task. It survives only
    while an `ask_user` clarification, a contact choice or a `"then"` chain is
    still open.
  - The prompt (`BrainPrompts.kt`) makes July Jarvis-like, bilingual
    English/Tamil/Tanglish, and instructs it to ask one short question when a
    detail is missing rather than guess. It sees profile *labels* only.
- **Needle 3 (on-device):** `needle3.cact` handles text/tool calls and
  `whistle.cact` handles speech. Static tools are declared at init. If the full
  tool set does not fit the context, July retries with the core tools.
  Used when no key is saved, the cloud brain is off, or every provider failed.

### Voice output

`VoiceOutput.kt` loads Sherpa-ONNX VITS models from
`filesDir/tts_models/en_IN/` and `ta_IN/` (`model.onnx` + `tokens.txt`, optional
`lexicon.txt` and `espeak-ng-data/`) and generates speech entirely on the phone.
Tamil is chosen when the reply contains Tamil script; the pace is set to `0.88`
for a calm assistant. The Sherpa runtime is optional and loaded by reflection,
so the app still builds and runs when the AAR or models are absent. In that case
`speak()` falls back to the phone's TTS with the best installed female Indian
voice. Generation counters cancel stale audio when a new reply starts, and
tapping the floating pill stops speech immediately.

---

## 3. Tools (`ToolRegistry.kt`)

Add tools in one place; the Groq schema and Needle schema are generated from the
same list.

| Tool | Arguments | Base risk | Notes |
|---|---|---|---|
| `open_app` | `app_name` | AUTO | Resolves any launcher activity by label; payment/banking packages are refused |
| `click_text` | `text` | AUTO → policy | Exact/partial/fuzzy match, scroll, search fallback, skips ImageViews |
| `type_text` | `text` | AUTO → policy | Focused field first, password/OTP fields refused |
| `send_message` | `app`, `contact`, `message` | CONFIRM | Any messaging app: WhatsApp/SMS/Telegram deep link, then UI automation for Instagram, Messenger and others |
| `ask_user` | `question` | AUTO | Speaks one short question instead of guessing a missing detail |
| `send_whatsapp_message` | `contact`, `message` | CONFIRM | Verifies chat before typing; uses WhatsApp's `entry`/`send` IDs |
| `send_sms` | `contact`, `message` | CONFIRM | Looks up the contact (or uses a number), then sends multipart SMS |
| `open_url` | `url` | AUTO | Opens an http(s) link, waits for the page to settle, then can read a form |
| `read_form` | — | AUTO | Lists visible field labels and filled state; secrets flagged, never values |
| `fill_form` | `profile?` | AUTO | Fills the current form from a saved encrypted profile; asks for missing fields one at a time |
| `submit_form` | — | CONFIRM | Taps Submit/Send/Done/Apply after spoken confirmation |
| `read_sms` | `count?` | AUTO | Newest inbox messages; codes, bank alerts and credential text are skipped |
| `call_contact` | `name_or_number` | CONFIRM | Contacts lookup; asks which person when a name is ambiguous |
| `answer_call` | — | AUTO | Clicks Answer on the in-call UI |
| `decline_call` | — | AUTO | Clicks Decline/End call |
| `web_search` | `query` | AUTO | Opens Google in the browser |
| `youtube_search` | `query` | AUTO | Opens YouTube results |
| `set_alarm` | `hour`, `minute`, `label?` | AUTO | `AlarmClock.ACTION_SET_ALARM`, 24-hour |
| `set_timer` | `seconds`, `label?` | AUTO | `AlarmClock.ACTION_SET_TIMER` |
| `create_calendar_event` | `title`, `hour?`, `minute?`, `day?`, `duration_minutes?` | AUTO | Opens the calendar insert screen pre-filled |
| `navigate_to` | `destination` | AUTO | `google.navigation:` via Maps, `geo:` fallback |
| `media_control` | `action`, `app?` | AUTO | play/pause/next/previous/stop via media keys; can open an app first |
| `set_volume` | `level`, `stream?` | AUTO | 0–100 %, music/ring/alarm/call |
| `system_control` | `target`, `action?` | AUTO | torch, Do Not Disturb (switch); Wi-Fi/Bluetooth/sound (open panel) |
| `read_notifications` | `count?` | AUTO | Reads only notifications that pass the redaction policy |
| `read_screen` | `max_lines` | AUTO | Refuses sensitive screens |
| `open_search_result` | `index` | CONFIRM | Clicks the nth result row |
| `press_back` | — | AUTO | Global back |
| `go_home` | — | AUTO | Global home |
| `scroll_down` | — | AUTO | Scrolls the largest scrollable container |

Tool implementations live in `AssistantService.executeAction()` and the
accessibility helpers in `JulyAccessibilityService`.

---

## 4. Safety model (`ActionPolicy.kt`)

Nothing from the LLM is trusted. Each call is classified before execution, and
the accessibility service re-checks dangerous cases at execution time.

| Risk | Meaning |
|---|---|
| `AUTO` | Execute immediately |
| `CONFIRM` | Speak the plan and wait for "yes" / "no"; 20 s timeout |
| `BLOCK` | Refuse and say why |

### Hard blocks

- **Password fields:** `AccessibilityNodeInfo.isPassword`, or input type
  `TEXT_VARIATION_PASSWORD`, `VISIBLE_PASSWORD`, `WEB_PASSWORD`,
  `NUMBER_VARIATION_PASSWORD`.
- **Custom PIN / OTP pads:** a screen with a password field or eight or more
  clickable single-digit buttons *plus* text such as "Enter PIN", "Enter
  4-digit", "App lock", "Enter passcode" is treated as a secret-entry screen and
  July refuses every tap and every type on it. A plain calculator keypad is not
  blocked.
- **Sensitive packages:** exact list (Google Pay, PhonePe, Paytm, Samsung Pay,
  PayPal, BHIM, CRED, Razorpay, Stripe, Zerodha, Groww, …) plus package-name
  fragments (`bank`, `upi`, `wallet`, `finance`, `broker`, `trading`, …) plus
  everything in `assets/protected_packages.txt` (~90 Indian bank, UPI, wallet and
  broker packages, including prefix rules).
- **Sensitive screens:** visible text containing `enter UPI PIN`, `enter OTP`,
  `CVV`, `card number`, `passcode`, `verification code`, `confirm password`,
  `amount to pay`, etc. (single strong phrase or two weaker ones).
- **Payment buttons:** `pay`, `pay now`, `pay ₹…`, `transfer`, `send money`,
  `place order`, `buy now`, `checkout`, `add beneficiary`, `scan QR`, etc.
- **Chat allowlist:** ordinary chat text can contain "send money" and "upi id"
  in conversation, so a narrow allowlist of messaging packages skips only the
  *two weak phrases* heuristic. Password fields, PIN pads, strong credential
  phrases and every protected/bank package still block normally.
- **Locked device:** every action except answering/declining a call.
- **Notification content:** whole-word matching on `otp`, `password`, `pin`,
  `cvv`, `aadhaar`, `ifsc`, …; any notification from a protected package; and a
  short message that is mostly a 4–8 digit number (unless it looks like an order,
  booking or coupon code). Title, short text and multi-line `BIG_TEXT` are all
  checked. Rejected notifications never enter the in-memory list.
- **SMS text:** reading SMS applies an extra finance filter (`debited`,
  `credited`, `balance`, `a/c`, `upi`, `emi`, …), so bank alerts are never read
  aloud even if they contain no classic credential word.

### Confirmations

- Sending a WhatsApp message (always).
- Sending an SMS (always).
- Placing a call.
- Destructive or security-sensitive taps: delete, uninstall, clear data, reset,
  logout, disable, install, allow/grant, confirm/authorize/approve, etc.
- Any action whose model confidence is below 0.7.
- Ambiguous contact names: July asks "I found Krishna SRM, Krishna Home. Which
  one?" and accepts a name or "the first one".

Every confirmation is spoken **and** shown as Yes/No buttons on the ongoing
notification, so muting speech cannot make July act without visible feedback.

**Dry run.** When the Dry run setting is on, July speaks the plan ("I would text
… to Krishna. Nothing was changed.") and executes nothing. It is the safest way
to check that a new phrasing maps to the right tool.

### Auditing

`AuditLog` records `heard`, `july`, `ai`, `confirm`, `blocked`, `action`,
`failed`, `repeat`, `dry` and `answer` entries with timestamps. It keeps the
newest **200** entries for **7 days**, both in memory and in
`files/july_audit.log`. The file is rewritten at startup so it cannot grow for
ever. Nothing leaves the phone unless you tap **Share**, which uses the Android
share sheet (a manual export through an app you choose).

---

## 5. Project layout

```
JulyAssistant/
├── README.md                        ← this file
├── TODO.md                          ← remaining work / handoff checklist
├── AndroidApp/                      ← the Android project
│   ├── gradle.properties            ← JDK + memory settings
│   ├── local.properties             ← sdk.dir and groqApiKey (not committed)
│   └── app/src/main/
│       ├── AndroidManifest.xml
│       ├── assets/needle3.cact       (~34 MB text/tool model)
│       ├── assets/whistle.cact       (~1.7 MB speech model)
│       ├── assets/protected_packages.txt  editable never-touch app list
│       ├── cpp/                      ← JNI bridge + libneedle.a
│       ├── java/com/july/assistant/
│       │   ├── MainActivity.kt           bottom-nav app shell
│       │   ├── AssistantService.kt       mic, brain loop, tools, forms, TTS
│       │   ├── Brain.kt                  Groq/Gemini chain + fallback
│       │   ├── BrainPrompts.kt           the single system prompt + device line
│       │   ├── ApiKeys.kt                encrypted keys for every provider
│       │   ├── SecretBox.kt              AES-GCM Keystore helper
│       │   ├── GroqStt.kt                Whisper STT (in-memory WAV + multipart)
│       │   ├── VoiceOutput.kt            Sherpa-ONNX VITS + reflection + fallback
│       │   ├── DeviceContext.kt          local time/battery/headphone prompt line
│       │   ├── Profiles.kt               encrypted multi-profile store
│       │   ├── FormSession.kt            local form matching / missing-field queue
│       │   ├── Messaging.kt              app resolution + deep links
│       │   ├── ui/                       Home, Chats, People, Settings, components
│       │   ├── JulyAccessibilityService.kt  tapping/typing/reading/forms
│       │   ├── JulyNotificationListener.kt  filtered notification reader
│       │   ├── JulyTileService.kt        Quick Settings tile
│       │   ├── JulyWidgetProvider.kt     home-screen Listen/Stop widget
│       │   ├── ActionPolicy.kt            the security gate
│       │   ├── NotificationPolicy.kt      notification + SMS redaction rules
│       │   ├── ToolRegistry.kt            tool list + schemas
│       │   ├── AppSettings.kt             persisted toggles + provider models
│       │   ├── AssistantState.kt          live UI state
│       │   ├── AuditLog.kt                local activity log + export
│       │   ├── ContactsHelper.kt          contact lookup + disambiguation
│       │   ├── Names.kt                   normalise + fuzzy name matching
│       │   ├── MyPeople.kt                user alias directory
│       │   ├── LocalCommands.kt           deterministic alarms/timers
│       │   ├── CommandSplitter.kt         "then" multi-step splitting
│       │   ├── ProtectedApps.kt           protected list + finance drift scan
│       │   ├── GroqKey.kt                 legacy facade over ApiKeys
│       │   ├── GroqHealth.kt              key/network test
│       │   ├── CrashLog.kt                local crash record
│       │   ├── NeedleBridge.kt            JNI declarations
│       │   └── JulyApp.kt                 initialises settings/log/list/key
│       └── res/
│           ├── layout/widget_july.xml
│           ├── drawable/widget_bg.xml
│           └── xml/accessibility_service_config.xml, july_widget_info.xml
├── models/needle-android/           ← original model downloads / CLI
├── cactus/                          ← upstream Cactus SDK (reference only)
└── .venv/                           ← Python env used to fetch models (dev only)
```

Only `AndroidApp/` ships. `cactus/`, `.venv/` and `models/` are development
references and do not need to be on the phone.

---

## 6. Build and install

### Prerequisites

- Windows with Android Studio installed at `E:\Android\Android Studio`
- SDK at `E:\Android\Sdk` (see `local.properties`)
- JDK 25 = Android Studio's bundled JBR (`E:\Android\Android Studio\jbr`)
- A phone with **arm64-v8a** (all modern Samsung/Google phones are)

### Build

```powershell
$env:JAVA_HOME = 'E:\Android\Android Studio\jbr'
cd E:\AndroidProjects\JulyAssistant\AndroidApp
.\gradlew.bat :app:assembleDebug
```

`gradle.properties` already pins the JDK toolchain to the Android Studio JBR.
The launcher still needs `JAVA_HOME` (or `java` on PATH), because Gradle itself
must start before it reads `gradle.properties`.

Output:

```
AndroidApp/app/build/outputs/apk/debug/app-debug.apk
```

The APK is ~64 MB because it contains two uncompressed `.cact` models.

### API keys (free tiers)

All keys are optional; add as many as you like and July will use the next one
when a provider is rate-limited. Each is typed into **Settings → Cloud brain**,
encrypted with its own AES-GCM key in the Android Keystore, and stored in
`july_secrets`. **Forget** deletes both the ciphertext and the Keystore entry.

| Provider | Where to get a free key | Default model |
|---|---|---|
| Groq | console.groq.com/keys | `qwen/qwen3.8-27b`, then `openai/gpt-oss-120b`; also powers Whisper STT |
| Google Gemini | aistudio.google.com/apikey (no card) | `gemini-2.5-flash`, then `gemini-2.5-flash-lite` |

**Groq free tier:** the primary brain and the Whisper recogniser share one key.
The model chain means a retired or busy model moves to the next one without a
settings change. When Groq's limit is reached, July moves to Gemini, then the
on-device model.

**Gemini free tier:** a separate free AI Studio quota. Keep billing disabled in
Google AI Studio — that is what keeps it free.

**Offline voice:** July generates English (India) and Tamil speech on the phone
with Sherpa-ONNX VITS. The runtime AAR is optional; copy it to
`AndroidApp/app/libs/` and place the models under
`filesDir/tts_models/en_IN/` and `ta_IN/` (`model.onnx`, `tokens.txt`, optional
`lexicon.txt` / `espeak-ng-data/`). With no model present, July uses the best
female `en-IN` / `ta-IN` voice installed on the phone. Install **Speech Services
by Google**, then download English (India) and Tamil voice data and pick a
female voice in **Settings → Voice**.

**Build-time fallback:** `AndroidApp/local.properties` may hold
`groqApiKey=gsk_...`; it becomes `BuildConfig.GROQ_API_KEY`. This is a
development convenience only and **is extractable from the APK — do not share an
APK built this way.** A stored key always wins, so an APK can be made harmless
by pressing **Forget**. Turn the cloud brain off in the UI to stay fully
offline.

### Release build

```powershell
$env:JAVA_HOME = 'E:\Android\Android Studio\jbr'
cd E:\AndroidProjects\JulyAssistant\AndroidApp
.\gradlew.bat :app:assembleRelease
```

Output: `app/build/outputs/apk/release/app-release-unsigned.apk` unless
`AndroidApp/keystore.properties` exists (gitignored) with:

```properties
storeFile=../july-release.jks
storePassword=…
keyAlias=july
keyPassword=…
```

R8 shrinking is on. `src/main/keepRules/rules.keep` keeps `NeedleBridge` because
the native code binds it by name. The debug build remains the one to install
while testing.

### Install on the phone (wireless ADB)

USB is not required. Android 11+ supports pairing over Wi-Fi from Developer
options, and everything below is done from PowerShell.

1. **Prepare the phone**
   - Settings → About phone → tap *Build number* 7 times.
   - Settings → Developer options → enable **Wireless debugging**.
   - Keep the phone and PC on the **same Wi-Fi network** (not guest Wi-Fi, not a
     VPN-only network).
2. **Pair** (one time per network, or after revoking authorisation)
   - On the phone: Developer options → Wireless debugging → **Pair device with
     pairing code**. It shows an IP:port and a 6-digit code, e.g.
     `192.168.1.42:37105` and `123456`.
   - On the PC:
     ```powershell
     $adb = 'E:\Android\Sdk\platform-tools\adb.exe'
     & $adb pair 192.168.1.42:37105
     # it prompts: Enter pairing code:
     # type 123456 and press Enter
     ```
3. **Connect** (the port is different from the pairing port)
   - On the phone, the main Wireless debugging screen shows
     `IP address & Port`, e.g. `192.168.1.42:41234`.
   - On the PC:
     ```powershell
     & $adb connect 192.168.1.42:41234
     & $adb devices
     ```
     You should see `192.168.1.42:41234   device`. If it says
     `unauthorized`, unlock the phone and accept the "Allow USB debugging?"
     dialog. If it says `offline`, run `& $adb disconnect` then connect again
     (the port changes whenever Wireless debugging is turned off and on).
4. **Install and launch**
   ```powershell
   & $adb -s 192.168.1.42:41234 install -r "E:\AndroidProjects\JulyAssistant\AndroidApp\app\build\outputs\apk\debug\app-debug.apk"
   & $adb -s 192.168.1.42:41234 shell monkey -p com.july.assistant -c android.intent.category.LAUNCHER 1
   ```
5. **Watch the logs while you test**
   ```powershell
   & $adb -s 192.168.1.42:41234 logcat -v time JulyAssistant:V JulyAccessibility:V JulyNotifications:V ProtectedApps:V AndroidRuntime:E *:S
   ```
6. **In the app**
   - Grant microphone, notifications, contacts and phone permissions.
   - Tap **Open accessibility settings**, enable **July Assistant Access**, go back.
   - Optional: tap **Allow SMS tools** if you want July to send/read texts.
   - For Tamil: install **Speech Services by Google**, then its English (India)
     and Tamil voice data. In July choose **Tamil**, then tap **Tamil voice**
     until you hear a female voice.
   - Optional: tap **Open notification access settings**, enable **July reads
     notifications**.
   - Optional: add the **July Assistant** Quick Settings tile or the home-screen
     widget (**Listen** / **Stop**).
   - If you want Do Not Disturb by voice, give July notification-policy access
     when it opens that setting.
   - Tap **Start listening**. The model takes a few seconds to load on first run.
7. Disable battery optimisation for July if your phone kills background apps
   (Settings → Apps → July Assistant → Battery → Unrestricted).

Useful extras:

```powershell
& $adb disconnect 192.168.1.42:41234           # drop the wireless link
& $adb -s 192.168.1.42:41234 shell pm clear com.july.assistant   # reset settings/logs
```

USB still works if you prefer: enable USB debugging, connect the cable, accept
the prompt, then use the same `adb install` command without `-s <serial>`.

### Common build problems

- **`JAVA_HOME is not set`** → run the export line above.
- **`jlink executable …vscode… does not exist`** → Gradle picked the VS Code
  JRE. `gradle.properties` pins the correct JDK and Gradle auto-detection is
  off. Also make sure `AndroidApp/gradle/gradle-daemon-jvm.properties` does not
  exist: that file lets Gradle auto-provision another JDK 25 and ignore the
  pinned one. It is gitignored, so delete it if it reappears.
- **Out of memory** → the Gradle daemon is capped at 2 GB; close other apps or
  lower `org.gradle.jvmargs`.

---

## 7. Usage examples

``` 
Open Instagram
Message Krishna on WhatsApp saying I will be late
Go to WhatsApp then click Krishna then send him I will be late on Monday
Send it to Sai SRM saying I reached home
Text Krishna saying I am on my way
Read my messages
Call Amma
Answer the call
Set an alarm for tomorrow 11.30 am
Set a timer for 10 minutes
Add a meeting to my calendar tomorrow at 4 pm
Navigate to the nearest petrol pump
Turn on the torch
Turn on Do Not Disturb
Pause the music
Play Spotify
Set volume to 40 percent
Read my notifications
Search YouTube for lo-fi beats
Read the screen
Do that again
Stop
```

Every one of these can be preceded by the wake phrase ("Hey July, …") when that
setting is on. "Do that again" repeats the previous command without needing to
repeat the whole sentence. With **Dry run** on, July only describes what it
would do.

To make names reliable, open the **People** tab and fill in **Name aliases**:

```
Sudhar-son | sudharson, sudhar son
Sai SRM    | sai srm, sai
Sai MGCV   | sai mgcv
Sai CARE   | sai care
```

Say "call Sai", and when July lists *Sai SRM, Sai MGCV, Sai CARE*, answer
"call Sai SRM" or "the second one".

With the "Require Hey July" setting off (the default), speak the command
directly. Turn it on to require "Hey July, …" first. The wake phrase is editable
(July listens for its last word, so "hey jarvis" wakes on "jarvis", and "ஜூலை"
also wakes it). For Tamil, choose **Tamil** (or **English + Tamil**). Tamil
commands need a cloud provider because the on-device model is English-only. If the
phone's own recogniser lacks Tamil, install **Speech Services by Google** (July
prefers it automatically).

WhatsApp sending always asks first:

> "Send 'I will be late' to Krishna on WhatsApp. Say yes or no."

Only then does July resolve the contact to a number on the phone (using your
aliases, fuzzy names and recent call frequency), open that exact chat with a
direct `send?phone=` link — it never searches or scrolls the chat list — verify
the title, type the message and press Send. If two different people match
closely, July asks "which one?" before opening WhatsApp.

### How July speaks

July answers the way Jarvis would — calm, brief and addressed to "sir"
("Very well, sir.", "Connecting you to Krishna, sir.", "Shall I proceed, sir?").
Speech is generated on the phone by Sherpa-ONNX VITS at rate 0.88 when the
optional runtime and models are present, and switches to a Tamil model when the
reply is in Tamil script. With no offline model, July prefers the installed
**female** Indian English voice and a female Tamil voice. If the engine has no
clearly female Tamil voice, July lifts the pitch slightly; use **Next English
voice** / **Next Tamil voice** in **Settings → Voice** to cycle through installed
phone voices and stop on a female one (it is saved). Use **Test English** /
**Test Tamil** to hear the on-device voice. **Brief answers** trims long replies
to the first sentence or two. The Aurora pill in the corner shows Listening,
Thinking, Speaking or Awaiting confirmation, and tapping it stops July.

Every recognised phrase and every spoken reply is saved automatically on the
phone. The **Chats** tab shows them as bubbles, with a separate activity
timeline for tool calls, confirmations and failures.

---

## 8. Privacy

- **Speech input:** with **Groq Whisper** ON and a key saved, the captured
  utterance is posted over HTTPS to Groq's transcription endpoint for the best
  Indian-accent/Tanglish accuracy. Turn it OFF (or go offline) to use Android's
  speech service; turn **Phone speech recognition** OFF to stay fully on the
  phone with the bundled `whistle.cact` model. The app falls back automatically
  at every step.
- Tool selection is on-device (Needle 3) unless a cloud provider is configured.
- With the cloud brain on, only the recognised **text** of the command, a short
  rolling history (cleared after each completed task) and a local device line
  (time, battery, charging, headphones) are sent over HTTPS to one provider at a
  time. If it is rate-limited, the same text is tried with the next provider.
  No audio, screen text, notifications, contacts or profile values are sent.
- Voice output is generated on the device. The phone's TTS is the only fallback;
  no sentence is sent to a voice vendor.
- The **People** alias list, profiles and the contacts database never leave the
  phone. Only the contact name you actually spoke may appear in text sent to a
  provider. Profiles contribute only their labels to the system prompt.
- Notifications stay on the phone. July keeps at most 30 filtered entries in
  memory and never uploads, edits or dismisses them. SMS bodies are read locally
  and filtered; they are never uploaded.
- Keys are stored AES-GCM-encrypted under per-provider Android Keystore aliases.
  A key compiled from `local.properties` is a development fallback only.
- The crash log and the finance-app drift scan are local files/lists; neither is
  uploaded and neither is sent to a provider.
- Audit logs, settings, the people list and the protected-app list are local.
- `android:allowBackup="false"`.
- The app never records while it is speaking and never records without the
  visible foreground notification.

---

## 9. Known limitations

- Runtime behaviour is unverified on a real phone in this workspace.
- Phone speech recognition depends on the phone's speech service. Without an
  offline language pack it needs data, and some OEMs do not support Tamil.
  July falls back to the bundled English-only model in that case.
- The offline VITS voice is silent until the optional Sherpa-ONNX AAR and the
  `en_IN` / `ta_IN` model folders are added; until then July uses the phone's
  female voice. Tamil commands/replies still need a cloud provider that
  understands Tamil; the on-device Needle model is English-only.
- Groq's free tier can be reached quickly with multi-turn tool calls. Add a free
  Google AI Studio key as the second provider for a separate quota.
- "Send him …" only works inside one chain after July clicked that chat, or
  after a contact was chosen; a fresh command needs the name again.
- Two people with the same name are listed only when their saved names differ
  enough to be scored separately; exact duplicates still need the alias list.
- `type_text` falls back to the last visible editable field when nothing is
  focused; this is convenient but can target the wrong box in unusual layouts.
- Custom PIN pads are detected by combining digit-button counts with screen
  keywords. A pad with no label and no password field can still slip through;
  the package-level blocks are the backstop.
- WhatsApp UI changes can break the `entry`/`send` view-id assumptions; the
  code then fails safely with a spoken message.
- Notification redaction is keyword- and pattern-based. A code phrased without
  any of the usual words could be read aloud; the notifications list is
  in-memory only and never uploaded.
- Wake word is regex-based, not a dedicated keyword spotter, so it can wake on
  "in July" and can miss a quiet "Hey July".
- Continuous listening costs battery; "listen only while the screen is on" helps
  but pauses the mic in a pocket. There is no press-to-talk mode yet.
- SMS sending is always confirmed, but delivery is fire-and-forget: the app does
  not report whether the carrier delivered it.
- Calendar events open the system insert screen; depending on the OEM calendar,
  the user may still need to tap Save.
- Wi-Fi and Bluetooth panels open the quick-settings panel rather than toggling
  silently (Android does not allow apps to flip them). Torch and Do Not Disturb
  do switch directly; DND needs notification-policy access.
- Cloud conversation history is text-only and resets when the service restarts.
- The finance drift scan is a name heuristic: it can flag a non-finance app and
  can miss a bank app whose display name contains none of its keywords. Extend
  `protected_packages.txt` when that happens.
- Native model assets are arm64-only, so x86_64 emulators cannot run the app.

---

## 10. Where to start when continuing

Read `TODO.md` first. The next milestone is a physical-device test pass:
install, verify the models load, verify accessibility taps, verify a cloud
provider's tool calls, then tune messaging, forms and the wake-word flows. The
most important code to understand is `ActionPolicy.kt` (safety) and
`AssistantService.handleVoiceInput()` (the conversation state machine).
