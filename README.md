# July Assistant

July is a personal Android voice assistant that runs on one phone. You speak, July
transcribes on-device, decides which action to take (with an optional Groq cloud
brain), and then uses Android's Accessibility Service to tap, type, open apps,
send WhatsApp messages, search, and place calls. It is built to be useful while
refusing the things that must never be automated: passwords, PINs, OTPs, banking
apps and payment buttons.

> **Status:** the code compiles, unit tests pass, Android lint passes, and a
> debug APK is produced (`AndroidApp/app/build/outputs/apk/debug/app-debug.apk`,
> ~66 MB). It has not yet been runtime-tested on a physical phone in this
> workspace (no device was attached, and the only emulator is x86_64 while the
> native model is arm64-only). See `TODO.md` for the exact verification
> checklist.

---

## 1. What works today

| Area | Implemented |
|---|---|
| Speech input | Continuous 16 kHz mono capture, RMS voice-activity detection, pre-roll, silence trimming, on-device transcription via Needle's `whistle.cact` speech model |
| Wake word | Optional `"Hey July"` gate (regex variants) plus command-verb wake (`open`, `click`, `send`, `call`, `search`, …); can be turned off for always-listening |
| Intent brain | Groq `openai/gpt-oss-120b` with a full tool schema, falling back to the on-device `needle3.cact` model |
| Speech output | Android TTS, Indian English when available, rate 0.85; can be muted |
| Phone control | Open any installed app, tap text, type text, back, home, scroll, read screen |
| Messaging | WhatsApp send with a yes/no confirmation, chat-title verification, message-box detection and Send-button detection |
| Calls | Contact lookup + `ACTION_CALL` (or `ACTION_DIAL` if permission denied), answer/decline via Accessibility on the in-call UI |
| Search | Google search and YouTube search, plus opening an nth search result |
| Safety | Central `ActionPolicy`, sensitive-package blocking, password-field refusal, payment-screen detection, destructive-action confirmation, locked-device blocking, audit log |
| UI | Home screen with service/model/accessibility status, last heard command, last action, settings toggles and recent activity |
| Settings | Groq on/off, wake-word required, calls on/off, speak replies on/off (SharedPreferences) |
| Logging | Local-only rolling audit log (file + in-memory), no uploads |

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
| `call_contact` | `name_or_number` | CONFIRM | Contacts lookup + `ACTION_CALL`, `ACTION_DIAL` fallback |
| `answer_call` | — | AUTO | Clicks Answer on the in-call UI |
| `decline_call` | — | AUTO | Clicks Decline/End call |
| `web_search` | `query` | AUTO | Opens Google in the browser |
| `youtube_search` | `query` | AUTO | Opens YouTube results |
| `read_screen` | `max_lines` | AUTO | Refuses sensitive screens |
| `open_search_result` | `index` | CONFIRM | Clicks the nth result |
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
- **Sensitive packages:** exact list (Google Pay, PhonePe, Paytm, Samsung Pay,
  PayPal, BHIM, CRED, Razorpay, Stripe, …) plus package-name fragments
  (`bank`, `upi`, `wallet`, `finance`, `broker`, `trading`, …).
- **Sensitive screens:** visible text containing `enter UPI PIN`, `enter OTP`,
  `CVV`, `card number`, `passcode`, `verification code`, `confirm password`,
  `amount to pay`, etc. (single strong phrase or two weaker ones).
- **Payment buttons:** `pay`, `pay now`, `pay ₹…`, `transfer`, `send money`,
  `place order`, `buy now`, `checkout`, `add beneficiary`, `scan QR`, etc.
- **Locked device:** every action except answering/declining a call.

### Confirmations

- Sending a WhatsApp message (always).
- Placing a call.
- Destructive or security-sensitive taps: delete, uninstall, clear data, reset,
  logout, disable, install, allow/grant, confirm/authorize/approve, etc.
- Any action whose model confidence is below 0.7.

### Auditing

`AuditLog` records `heard`, `ai`, `confirm`, `blocked`, `action`, `failed` and
`answer` entries with timestamps. The last 80 are kept in memory and appended to
`files/july_audit.log`. Nothing leaves the phone. The UI shows the newest 12.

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
│       ├── cpp/                      ← JNI bridge + libneedle.a
│       ├── java/com/july/assistant/
│       │   ├── MainActivity.kt           home screen
│       │   ├── AssistantService.kt       mic, brains, orchestration
│       │   ├── JulyAccessibilityService.kt  tapping/typing/reading
│       │   ├── ActionPolicy.kt            the security gate
│       │   ├── ToolRegistry.kt            tool list + schemas
│       │   ├── AppSettings.kt             persisted toggles
│       │   ├── AssistantState.kt          live UI state
│       │   ├── AuditLog.kt                local activity log
│       │   ├── ContactsHelper.kt          phone-number lookup
│       │   ├── NeedleBridge.kt            JNI declarations
│       │   └── JulyApp.kt                 initialises settings/log
│       └── res/xml/accessibility_service_config.xml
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

`AndroidApp/local.properties` holds:

```properties
groqApiKey=gsk_...
```

It is read at build time into `BuildConfig.GROQ_API_KEY`, is excluded by
`.gitignore`, and is never logged. **The key is still inside the APK and can be
extracted by anyone who has the APK — do not share the APK.** Rotate the key if
it leaks. Turn the cloud brain off in the UI to stay fully offline.

### Install on the phone

1. Enable Developer options → USB debugging, connect USB, accept the prompt.
2. `adb install -r AndroidApp/app/build/outputs/apk/debug/app-debug.apk`
3. Open **July Assistant** and grant microphone, notifications, contacts and
   phone permissions.
4. Tap **Open accessibility settings**, enable **July Assistant Access**, and
   return to the app. The status chip should turn to "Accessibility on".
5. Say **"Hey July, open WhatsApp"** (or with the wake-word toggle off, just
   **"open WhatsApp"**).
6. Disable battery optimisation for July if your phone kills background apps.

### Common build problems

- **`JAVA_HOME is not set`** → run the export line above.
- **`jlink executable …vscode… does not exist`** → the JDK toolchain picked the
  VS Code JRE. `gradle.properties` pins the correct JDK with
  `org.gradle.java.installations.paths`; keep it.
- **Out of memory** → the Gradle daemon is capped at 2 GB; close other apps or
  lower `org.gradle.jvmargs`.

---

## 7. Usage examples

```
"Hey July, open Instagram"
"Hey July, message Krishna on WhatsApp saying I will be late"
"Hey July, call Amma"
"Hey July, answer the call"
"Hey July, search YouTube for lo-fi beats"
"Hey July, read the screen"
"Hey July, stop"
```

WhatsApp sending always asks first:

> "Send 'I will be late' to Krishna on WhatsApp. Say yes or no."

Only then does July open WhatsApp, find the chat, verify the title, type the
message and press Send.

---

## 8. Privacy

- Speech recognition is on-device (Whistle).
- Tool selection is on-device (Needle 3) unless Groq is enabled.
- With Groq enabled, only the recognised **text** of the command (and up to
  three previous text exchanges) is sent over HTTPS. No audio, screen text,
  notifications or contacts are sent.
- Audit logs and settings are local files.
- `android:allowBackup="false"`.
- The app never records while it is speaking and never records without the
  visible foreground notification.

---

## 9. Known limitations

- Runtime behaviour is unverified on a real phone in this workspace.
- `type_text` falls back to the last visible editable field when nothing is
  focused; this is convenient but can target the wrong box in unusual layouts.
- Custom PIN pads made of individual digit buttons are not detected as password
  fields; screen-keyword detection is the fallback.
- WhatsApp UI changes can break the `entry`/`send` view-id assumptions; the
  code then fails safely with a spoken message.
- Wake word is regex-based, not a dedicated keyword spotter, so it can wake on
  "in July" and can miss a quiet "Hey July".
- Continuous listening costs battery; there is no press-to-talk mode yet.
- Only one language is configured (English/Indian English).
- Groq conversation history is text-only and resets when the service restarts.
- The model assets are arm64-only, so x86_64 emulators cannot run the app.

---

## 10. Where to start when continuing

Read `TODO.md` first. The next milestone is a physical-device test pass:
install, verify the models load, verify accessibility taps, verify Groq tool
calls, and then tune the WhatsApp and wake-word flows. The most important code
to understand is `ActionPolicy.kt` (safety) and `AssistantService.handleVoiceInput()`
(the conversation state machine).
