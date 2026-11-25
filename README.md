# July Assistant

July is a personal Android voice assistant that runs on one phone. You speak, July
transcribes on-device, decides which action to take (with an optional Groq cloud
brain), and then uses Android's Accessibility Service to tap, type, open apps,
send WhatsApp messages, search, and place calls. It is built to be useful while
refusing the things that must never be automated: passwords, PINs, OTPs, banking
apps and payment buttons.

> **Status:** the code compiles, **74 unit tests pass**, Android lint passes with
> no errors, and both debug and release builds succeed
> (`AndroidApp/app/build/outputs/apk/debug/app-debug.apk`, ~66 MB; the release
> APK is unsigned unless `keystore.properties` exists). It has not yet been
> runtime-tested on a physical phone in this workspace (no device was attached,
> and the only emulator is x86_64 while the native model is arm64-only).
> See `TODO.md` for the exact verification checklist and section 6 for wireless
> install steps.

---

## 1. What works today

| Area | Implemented |
|---|---|
| Speech input | Two engines: Android's speech recogniser (better Indian accents, English/Tamil, longer sentences) and the bundled offline `whistle.cact` model. Falls back automatically if the phone's service is missing |
| Wake word | Optional `"Hey July"` gate (regex variants) plus command-verb wake (`open`, `click`, `send`, `call`, `search`, …); can be turned off for always-listening |
| Intent brain | Groq `openai/gpt-oss-120b` with a full tool schema (English, Tamil and Tanglish), falling back to the on-device `needle3.cact` model |
| Speech output | Android TTS with the best installed Indian English female voice, network voices when available, Jarvis pace (rate 0.88), and a calm "sir" manner; switches to a Tamil voice when the reply is Tamil; can be muted |
| Phone control | Open any installed app, tap text, type text, back, home, scroll, read screen; asks when two installed apps score almost the same |
| Messaging | WhatsApp send with a yes/no confirmation, chat-title verification, message-box detection and Send-button detection; SMS send (always confirmed) and SMS read with code/bank filtering |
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
| Privacy tooling | Groq key typed in the UI and encrypted with an Android Keystore AES-GCM key (a compiled key is only a fallback); local crash log; finance-app drift scan |
| UI | Home screen with service/model/accessibility status, "hearing you" chip, last heard command, last action, settings, My people editor, Groq key editor + test, notification-access onboarding, SMS permission card, finance-drift card, crash card, a **Conversation** card showing "You:" / "July:" lines, full activity log with Share, and a Quick Settings tile |
| Widget | Home-screen widget with **Listen** / **Stop** and a live status line |
| Settings | Groq on/off, wake phrase (custom), calls, speak replies, brief answers, dry run, listen-only-screen-on, natural female voice, phone speech recognition, speech language (English / Tamil / English + Tamil), voice test/next, My people list |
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
                    │   Needle (on-device)   │   │   Groq (cloud)       │
                    │ needle3.cact (tools)   │   │ gpt-oss-120b         │
                    │ whistle.cact (speech)  │   │ tool calling         │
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
3. The PCM segment is sent to `NeedleBridge.nativeTranscribe(...)` with keyword
   biasing (`Hey July`, app names, `Call`, `Message`, `Search`, `Play`, `Open`).
4. Transcription text is lowercased and passed to `handleVoiceInput`.
5. While TTS is speaking, capture frames are discarded so July does not hear
   itself.

### Two brains

- **Groq (default when a key is present):** OpenAI-compatible chat completions
  with all tools, temperature 0, 4 s connect / 8 s read timeouts. It sends only
  the recognised command text and the last three exchanges, never mic audio or
  screen content. If the request fails or returns nothing, July falls back to
  the on-device model.
- **Needle 3 (on-device):** `needle3.cact` handles text/tool calls and
  `whistle.cact` handles speech. Static tools are declared at init. If the full
  tool set does not fit the context, July retries with the four core tools.

---

## 3. Tools (`ToolRegistry.kt`)

Add tools in one place; the Groq schema and Needle schema are generated from the
same list.

| Tool | Arguments | Base risk | Notes |
|---|---|---|---|
| `open_app` | `app_name` | AUTO | Resolves any launcher activity by label; payment/banking packages are refused |
| `click_text` | `text` | AUTO → policy | Exact/partial/fuzzy match, scroll, search fallback, skips ImageViews |
| `type_text` | `text` | AUTO → policy | Focused field first, password/OTP fields refused |
| `send_whatsapp_message` | `contact`, `message` | CONFIRM | Verifies chat before typing; uses WhatsApp's `entry`/`send` IDs |
| `send_sms` | `contact`, `message` | CONFIRM | Looks up the contact (or uses a number), then sends multipart SMS |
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
│       │   ├── MainActivity.kt           home screen
│       │   ├── AssistantService.kt       mic, brains, orchestration
│       │   ├── JulyAccessibilityService.kt  tapping/typing/reading
│       │   ├── JulyNotificationListener.kt  filtered notification reader
│       │   ├── JulyTileService.kt        Quick Settings tile
│       │   ├── JulyWidgetProvider.kt     home-screen Listen/Stop widget
│       │   ├── ActionPolicy.kt            the security gate
│       │   ├── NotificationPolicy.kt      notification + SMS redaction rules
│       │   ├── ToolRegistry.kt            tool list + schemas
│       │   ├── AppSettings.kt             persisted toggles
│       │   ├── AssistantState.kt          live UI state
│       │   ├── AuditLog.kt                local activity log + export
│       │   ├── ContactsHelper.kt          contact lookup + disambiguation
│       │   ├── Names.kt                   normalise + fuzzy name matching
│       │   ├── MyPeople.kt                user alias directory
│       │   ├── LocalCommands.kt           deterministic alarms/timers
│       │   ├── CommandSplitter.kt         "then" multi-step splitting
│       │   ├── ProtectedApps.kt           protected list + finance drift scan
│       │   ├── GroqKey.kt                 Keystore-encrypted API key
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

The APK is ~66 MB because it contains two uncompressed `.cact` models.

### Groq key

There are two ways to give July a Groq key:

1. **Typed in the app (recommended).** Paste the key into the **Groq key** field
   on the home screen and tap **Save key**. It is encrypted with an AES-GCM key
   held in the Android Keystore and stored in `july_secrets`. **Forget key**
   deletes both the ciphertext and the Keystore entry.
2. **Build-time fallback.** `AndroidApp/local.properties` may hold
   `groqApiKey=gsk_...`; it becomes `BuildConfig.GROQ_API_KEY`. This is a
   development convenience only and **is extractable from the APK — do not share
   an APK built this way.**

A stored key always wins over the compiled fallback, so an APK can be made
harmless by forgetting the key. Turn the cloud brain off in the UI to stay fully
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

To make names reliable, fill in **My people** on the home screen:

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
commands need the Groq key because the on-device model is English-only. If the
phone's own recogniser lacks Tamil, install **Speech Services by Google** (July
prefers it automatically).

WhatsApp sending always asks first:

> "Send 'I will be late' to Krishna on WhatsApp. Say yes or no."

Only then does July open WhatsApp, find the chat, verify the title, type the
message and press Send.

### How July speaks

July answers the way Jarvis would — calm, brief and addressed to "sir"
("Very well, sir.", "Connecting you to Krishna, sir.", "Shall I proceed, sir?").
Speech rate is 0.88, slower than a normal assistant. July prefers the installed
**female** Indian English voice, and switches to a female Tamil voice when the
reply is in Tamil. Tamil reply text is written in Tamil script. If the engine has
no clearly female Tamil voice, July lifts the pitch slightly; use the **Tamil
voice** button on the home screen to cycle through installed voices and stop on a
female one (it is saved). **Brief answers** trims long replies to the first
sentence or two.

Every recognised phrase and every spoken reply is saved automatically on the
phone. The home screen's **Conversation** card shows them as "You:" / "July:"
lines — nothing needs to be typed. The full list is in the Activity card.

---

## 8. Privacy

- **Speech input:** with "Phone speech recognition" ON (the default), audio is
  handled by Android's speech service — usually Google, which may send audio to
  its servers unless you have downloaded the offline language pack. Turn the
  switch OFF to keep everything on the phone with the bundled `whistle.cact`
  model. The app falls back to Whistle automatically if the phone service is
  unavailable.
- Tool selection is on-device (Needle 3) unless Groq is enabled.
- With Groq enabled, only the recognised **text** of the command (and up to
  three previous text exchanges) is sent over HTTPS. No audio, screen text,
  notifications or contacts are sent.
- The **My people** alias list and the contacts database never leave the phone.
  Only the contact name you actually spoke may appear in text sent to Groq.
- Notifications stay on the phone. July keeps at most 30 filtered entries in
  memory and never uploads, edits or dismisses them. SMS bodies are read locally
  and filtered; they are never uploaded.
- The Groq key is stored AES-GCM-encrypted under an Android Keystore key. A key
  compiled from `local.properties` is a development fallback only.
- The crash log and the finance-app drift scan are local files/lists; neither is
  uploaded and neither is sent to Groq.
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
- Tamil commands/replies need Groq (or a model that understands Tamil); the
  on-device Needle model is English-only. Tamil TTS needs Tamil voice data
  installed in the phone's TTS engine. The app prefers Google's speech service,
  but if it is missing the OEM service may not support `ta-IN`.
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
- Groq conversation history is text-only and resets when the service restarts.
- The finance drift scan is a name heuristic: it can flag a non-finance app and
  can miss a bank app whose display name contains none of its keywords. Extend
  `protected_packages.txt` when that happens.
- Native model assets are arm64-only, so x86_64 emulators cannot run the app.

---

## 10. Where to start when continuing

Read `TODO.md` first. The next milestone is a physical-device test pass:
install, verify the models load, verify accessibility taps, verify Groq tool
calls, and then tune the WhatsApp and wake-word flows. The most important code
to understand is `ActionPolicy.kt` (safety) and `AssistantService.handleVoiceInput()`
(the conversation state machine).
