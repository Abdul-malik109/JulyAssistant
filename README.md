<div align="center">

<img src="docs/logo.png" alt="July Assistant logo" width="128" height="128" />

# July Assistant

**A calm, privacy-first Android voice assistant with 3-slot BYOK AI routing,
zero-token local commands, offline Sherpa-ONNX voice output, and accessibility UI
automation — built for 4 GB RAM devices.**

[![Android CI](https://github.com/Abdul-malik109/JulyAssistant/actions/workflows/android-ci.yml/badge.svg)](https://github.com/Abdul-malik109/JulyAssistant/actions/workflows/android-ci.yml)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20(API%2026%2B)-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://github.com/Abdul-malik109/JulyAssistant)
[![Kotlin](https://img.shields.io/badge/Kotlin%20%2B%20Compose-2.2.10-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)](https://github.com/Abdul-malik109/JulyAssistant)
[![License](https://img.shields.io/badge/License-MIT-74A266?style=for-the-badge)](LICENSE)
[![Privacy](https://img.shields.io/badge/Privacy-Zero%20Telemetry%20%7C%20BYOK-52392C?style=for-the-badge)](PRIVACY.md)

</div>

---

## Overview

July Assistant turns an Android phone into a hands-free voice agent that can control
hardware switches, navigate apps, send messages, handle calls, search Google Drive,
and answer questions in English or Tamil/Tanglish.

July uses a **Universal 3-Slot Bring-Your-Own-Key (BYOK)** design. You choose the
Brain, speech-to-text (STT), and text-to-speech (TTS) providers and paste your own
keys. Groq, OpenAI, Anthropic, Google Gemini, OpenRouter, and custom OpenAI-compatible
endpoints are supported. Deterministic **zero-token local commands** handle hardware
and app actions without calling an LLM, and **Sherpa-ONNX** provides offline neural
TTS. There is no bundled offline LLM: cloud answers need a key, while local commands
keep working without one.

July has **no backend, no analytics, and no telemetry**. Requests go directly from
your phone to the provider you configured.

### Obsidian Frost UI

The Compose interface uses a low-glare **obsidian frosted-glass** design system:
deep charcoal `#0E0E0F` base, subtle smoked-bronze and sage ambient glows, translucent
glass cards with hairline rims, sage active accents, and crimson destructive actions.
On Android 12+ the static ambient backdrop uses a lightweight `Modifier.blur`; older
versions fall back to plain gradients. There are no third-party blur libraries and no
per-frame screen capture.

* **Home:** minimal logo header, live state pill (`Live` / `Off` / `Paused` /
  `Sleeping`), a calm orb hero with **Tap to talk** and **Stop**, a 2×2 capability
  grid (**Calls**, **Messages**, **Forms**, **Controls**), and one neutral prompt hint.
* **People:** glass cards for **Friends & Aliases** and encrypted **Profiles**, clean
  editor dialogs, and three short name-resolution rules.
* **Settings:** a 7-row glass hub with dedicated sub-pages and system Back handling:
  1. **AI & Voice Slots** — BYOK keys, auto-detection, custom base URLs/models,
     **Test All 3 Slots**, Gemini Live model and extended thinking. Protected by
     `FLAG_SECURE`.
  2. **Vision & Safety** — Jev visual co-processor settings and an `ActionPolicy`
     protection summary.
  3. **Voice & Speech** — STT/TTS engines, Sherpa-ONNX/Android voice status, and
     Real-Time Live Voice.
  4. **Behaviour** — wake word, reply style, confirmation toggles, and service controls.
  5. **Apps & Defaults** — default music app and routing defaults.
  6. **Permissions & Service** — live `On` / `Off` pills for Accessibility,
     Modify System Settings, Do Not Disturb, microphone, location, notifications,
     notification access, and SMS tools; each row opens the right Android screen.
  7. **About & Privacy** — version, encryption summary, and policy links.

---

## Screenshots

<!-- Add files under docs/screenshots/ and uncomment this block to show them.
<p align="center">
  <img src="docs/screenshots/home.png" alt="Home screen" width="260" />
  <img src="docs/screenshots/settings.png" alt="Settings hub" width="260" />
  <img src="docs/screenshots/people.png" alt="People screen" width="260" />
</p>
-->

Screenshot files are intentionally not linked until they exist, so this README has
no broken images.

---

## Architecture

```mermaid
flowchart TD
    User([Voice / Quick Command]) --> EchoGate[Acoustic Echo Canceler & Media Gate]
    EchoGate --> LocalRouter{0-Token Local Command?}
    LocalRouter -- Yes --> InstantExec[Hardware / App / Settings Execution]
    LocalRouter -- No --> STT[Slot 2: STT Engine<br/>Whisper / Android Speech]
    STT --> Brain[Slot 1: Brain LLM<br/>OpenAI-Compatible / Anthropic / Gemini]
    Brain --> Policy{ActionPolicy Safety Gate<br/>Blocks UPI, Banking & Passwords}
    Policy -- Safe --> Exec[Accessibility UI Automation & System Intents]
    Policy -- Sensitive --> Confirm[Spoken User Confirmation]
    Exec --> TTS[Slot 3: TTS Voice Output<br/>Sherpa-ONNX / OpenAI TTS / Android TTS]
    Brain -. optional visual fallback .-> Jev[JevClient<br/>TypeSafe visual co-processor]
    Jev -. advisory only .-> Policy
    Secrets[ApiKeys<br/>DataStore 1.3.0 + Tink 1.24.0 + Android Keystore] -. decrypts at use .-> Brain
    Secrets -. decrypts at use .-> STT
    Secrets -. decrypts at use .-> TTS
```

**3-slot BYOK.** Key prefixes are auto-detected when you paste a key:

| Prefix | Provider detected |
| :--- | :--- |
| `gsk_` | Groq |
| `sk-ant-` | Anthropic |
| `AIza` | Google Gemini |
| `sk-or-` | OpenRouter |
| `sk-proj-`, `sk-` | OpenAI |

Custom base URLs and model IDs are supported per slot.

---

## Core Capabilities

| Category | What July Can Do | Execution Mode |
| :--- | :--- | :--- |
| **3-Slot BYOK** | Configure Brain (OpenAI, Groq, Anthropic, Gemini, OpenRouter, custom), STT (Groq Whisper or Android Speech), and TTS (Sherpa-ONNX, OpenAI TTS, or Android TTS) | Encrypted with DataStore + Tink + Android Keystore |
| **Zero-Token Local Control** | Torch, battery status, media play/pause/next/previous, volume, brightness, ringer mode, screen timeout, alarms, timers, calendar events, screenshots, and shutdown | Local commands, no API tokens |
| **Messaging & Calls** | Phonetic + call-log contact matching, duplicate-name disambiguation, WhatsApp message sending, incoming call answering, speakerphone, and call hanging up | Accessibility + `TelecomManager` |
| **App & Media Automation** | Launch installed apps dynamically, play tracks in your music app or YouTube, in-app search, YouTube channel/video tab gating | `PackageManager` + Accessibility UI tree |
| **Google Drive Workflows** | Multi-account switching, Drive file search, public link access, and WhatsApp sharing | Accessibility + clipboard routing |
| **Maps & Navigation** | Spoken navigation requests routed to Google Maps with safe confirmation of destinations | `MapsAssistant` |
| **Voice Recorder Handoff** | Open Voice Recorder, pause July's microphone while recording (Recorder Active pill), save/rename/delete recordings, then resume | `AudioRecordingCallback` |
| **Quick Settings & Hardware** | Wi-Fi connect/disconnect, Personal Hotspot toggle/password/device limit, Location, Battery Saver, Dark Mode, QR Scanner, and single/all Recents cleanup | System Settings + Accessibility |
| **Social & Search** | Instagram and Facebook search/open, opening Messages/Chats, Messenger, with explicit search-only guardrails for Play Store and food delivery apps | `Batch3Features` + Accessibility |
| **ChatGPT / Gemini / Claude New-Chat Flows** | Start new chats with ChatGPT, Gemini, and Claude through their dedicated UI flows | `ChatGptNewChatUi`, `GeminiNewChatUi`, `FormSession` |
| **Strict Privacy & Safety** | Hard-blocks automation, screenshots, screen reading, and `pick_best_on_screen` inside banking, UPI, payment, and password screens | `ActionPolicy.kt` |

---

## Quick Start

### 1. Prerequisites

* **Android device:** Android 8.0+ (API 26+); tested on 4 GB RAM devices
* **Build tools:** JDK 17 or newer (JDK 21 recommended) and Android SDK with API 37
  platforms/build-tools; Android Studio is optional
* **API keys (only for cloud answers):** Groq, OpenAI, Anthropic, Gemini, OpenRouter,
  or an OpenAI-compatible endpoint. Local commands and offline Sherpa TTS work
  without any key.

### 2. Clone and Build

```bash
git clone https://github.com/Abdul-malik109/JulyAssistant.git
cd JulyAssistant/AndroidApp
./gradlew assembleDebug
```

On Windows:

```powershell
git clone https://github.com/Abdul-malik109/JulyAssistant.git
cd JulyAssistant\AndroidApp
.\gradlew.bat assembleDebug
```

Install the generated APK:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Configure the Android SDK path with the `ANDROID_HOME` environment variable or a
local `AndroidApp/local.properties` (`sdk.dir=...`). `local.properties` is gitignored.

### 3. Release Build and Signing

The release build runs R8 minification and resource shrinking. Signing credentials
are read from environment variables first, then from an untracked
`AndroidApp/keystore.properties`, and are never committed or embedded in source.

```powershell
$env:RELEASE_STORE_FILE = "..\july-release.jks"
$env:RELEASE_STORE_PASSWORD = "..."
$env:RELEASE_KEY_ALIAS = "july"
$env:RELEASE_KEY_PASSWORD = "..."
.\gradlew.bat assembleRelease
```

Or create `AndroidApp/keystore.properties`:

```properties
storeFile=../july-release.jks
storePassword=...
keyAlias=july
keyPassword=...
```

Without complete credentials the build still succeeds and produces an unsigned
release APK (`app/build/outputs/apk/release/app-release-unsigned.apk`).

Generate a keystore once, store it outside the repository, and back it up securely:

```bash
keytool -genkeypair -v -keystore july-release.jks -alias july \
  -keyalg RSA -keysize 4096 -validity 10000
```

### 4. First-Time Phone Permissions

1. **Accessibility Service:** Settings → Accessibility → July Assistant Access → ON.
   This enables UI tapping, scrolling, reading labels, and the floating status pill,
   which is drawn as an accessibility overlay and needs no extra permission.
2. **Modify System Settings:** allow modifying system settings for direct brightness
   and screen-timeout writes.
3. **Do Not Disturb Access:** required for Silent / Mute mode switching.
4. **Other permissions:** microphone, notifications, contacts, phone, camera, and
   location are requested when you first use the features that need them.
5. **Configure 3-Slot BYOK:** July → Settings → **AI & Voice Slots**, paste your
   Brain, STT, and TTS keys, then tap **Test All 3 Slots**. Use **Android Speech**
   for on-device STT and **Sherpa-ONNX** for offline TTS.

The **Permissions & Service** settings page shows live `On` / `Off` status for each
permission and opens the correct Android settings screen when tapped.

---

## Example Voice Commands

```text
# Instant local and hardware commands (0 tokens)
"Turn on torch"  |  "Set brightness to 40%"  |  "Put phone on vibrate"
"Set an alarm for 6:30 AM"  |  "Set a timer for 2 minutes"  |  "Turn off July"

# Media and voice recorder
"Play a relaxing playlist"                  # Plays in your default music app
"Play a cooking video on YouTube"           # Routes explicitly to YouTube
"Turn on voice recorder"                    # Pauses July's mic while recording
"Save recording as project notes"           # Saves the file and resumes July

# Messaging, Drive, Maps and web
"Send a message in WhatsApp to Arun saying I reached home"
"Open Google Drive and switch account to Meera Nair"
"Search for proposal.pdf in Drive, make it public and share it to Arun on WhatsApp"
"Navigate to Marina Beach in Maps"
"Open Google and search for mountain wallpapers"  ->  "Switch to Images"

# Search guardrails
"Search Instagram for coffee shops"
"Open Instagram messages from Priya"
"Search Play Store for a notes app"         # Search only; installs stay manual
```

---

## Security and Privacy

* **Encrypted API keys:** stored in DataStore `1.3.0` and encrypted with Tink `1.24.0`
  AEAD using an Android Keystore master key. Legacy plaintext entries in
  `SharedPreferences("july_secrets")` are migrated and deleted. There is no plaintext
  fallback.
* **No release log files:** release builds write no diagnostic, crash, or replay
  logs. Secret values, OTPs, authorization headers, HTTP bodies, and raw screen text
  are never logged.
* **Network:** cleartext traffic is disabled by `network_security_config.xml` and
  only system CAs are trusted.
* **Screen capture:** the main window and Settings use `FLAG_SECURE`, and
  `pick_best_on_screen` refuses to capture or send sensitive screens.
* **Safety policy:** `ActionPolicy.kt` gates every tool call and blocks automation
  on banking, UPI, payment, wallet, brokerage, and password screens. Destructive
  actions ask first.
* **Backup:** Android backup and data extraction are disabled and explicitly exclude
  app data.
* **No telemetry:** no analytics, crash reporting, or tracking SDKs.
* **No build-time secrets:** keys are supplied by the user at runtime and stored
  encrypted on-device.

See [SECURITY.md](SECURITY.md) for the vulnerability reporting process and
[PRIVACY.md](PRIVACY.md) for what data leaves the device.

---

## Testing and CI

Unit tests are pure JVM tests and need no device:

```bash
cd AndroidApp
./gradlew :app:testDebugUnitTest
```

Full local verification (from `AndroidApp`):

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

GitHub Actions runs the unit test suite and builds a debug APK on every push and
pull request (`.github/workflows/android-ci.yml`).

---

## Project Structure

```text
JulyAssistant/
├── AndroidApp/
│   ├── app/
│   │   ├── build.gradle.kts          # SDK levels, release signing, R8, dependencies
│   │   ├── proguard-rules.pro        # Keep rules for Sherpa-ONNX, org.json, Tink, JNI
│   │   └── src/
│   │      ├── main/java/com/july/assistant/
│   │      │   ├── ApiKeys.kt          # DataStore + Tink + Keystore secret store
│   │      │   ├── SecretBox.kt        # AEAD encryption helper
│   │      │   ├── Byok.kt             # Provider detection and 3-slot routing
│   │      │   ├── Brain.kt            # OpenAI-compatible / Anthropic / Gemini clients
│   │      │   ├── AssistantService.kt # Voice pipeline, tools, vision, and automation
│   │      │   ├── ActionPolicy.kt     # Sensitive-screen and risk policy
│   │      │   ├── LocalCommands.kt    # Zero-token command parsing
│   │      │   ├── JulyAccessibilityService.kt
│   │      │   ├── VoiceOutput.kt      # Sherpa-ONNX / OpenAI / Android TTS
│   │      │   ├── Batch3Features.kt   # Social, browser, Play/food guardrails
│   │      │   └── ui/                 # Obsidian glass Compose screens
│   │      ├── main/res/xml/          # network security, backup, accessibility configs
│   │      └── test/                  # JVM unit tests
│   └── gradle/libs.versions.toml
├── .github/workflows/android-ci.yml
├── SECURITY.md
├── PRIVACY.md
├── LICENSE
└── README.md
```

---

## Known Limitations

* Voice recognition and cloud answers need network access and a valid provider key;
  offline mode covers local commands and Sherpa TTS only.
* OEM accessibility implementations vary. Switch handling and exact media-title
  matching can behave differently across Android skins.
* Play Store, food-delivery, and other high-risk flows are intentionally
  search-only or refusal-first; July will not complete purchases or installations
  for you.
* Jev visual fallback for stubborn WebView targets is still being refined.

---

## Contributing

Contributions, bug reports, and device-specific OEM accessibility fixes are welcome.

1. Fork the repository and create a feature branch
   (`git checkout -b feature/your-feature`).
2. Run `./gradlew :app:testDebugUnitTest` before submitting.
3. Open a pull request describing the device model and Android version you tested.
4. Never commit API keys, keystores, `keystore.properties`, or `local.properties`.

---

## License

Distributed under the **MIT License**. See [LICENSE](LICENSE) for more information.


## STT & TTS Architecture (Zero OS Fallbacks)

July Assistant does **not** use Android `SpeechRecognizer` or Android system `TextToSpeech` fallbacks:

- **STT (Speech-to-Text):**
  - **Offline English streaming:** Moonshine Voice (`ai.moonshine:moonshine-voice`) with on-demand `tiny-streaming` (34M) and `small-streaming` (123M) downloads stored in `files/models/moonshine/<arch>/`.
  - **Multilingual / Tamil / Tanglish / Auto (BYOK):** Groq Whisper (`whisper-large-v3-turbo`, HTTPS).
- **TTS (Text-to-Speech):**
  - **Offline Primary (Tamil, English, code-mixing & zero-shot voice cloning):** `codebucketsolutions/pocket-tts-multilingual-GGUF` (`pocket-tts-multilingual-q8_0.gguf` 85 MB + `mmproj-pocket-tts-multilingual-f32.gguf` 60 MB = **145 MB** on-demand download) stored in `files/models/pocket-tts/`.
  - **Cloud TTS API (BYOK):** Pluggable HTTPS-only adapter supporting OpenAI-compatible `/v1/audio/speech` (including Groq Orpheus), ElevenLabs (`xi-api-key`), and custom HTTPS endpoints with encrypted API key storage.
- **Voice Cloning:** Multi-voice local library in Settings → Voice & Speech → Manage / Clone Voices (or say `"clone voice"` / `"switch voice to <name>"`). All voice clips remain strictly in `files/voices/`, excluded from backups, and never uploaded.

### Attribution
"Multilingual Pocket TTS" by Thanushttk (https://huggingface.co/Thanushttk/pocket-tts-multilingual) — CC BY 4.0, converted to GGUF by `codebucketsolutions/pocket-tts-multilingual-GGUF`; built on Pocket TTS by Kyutai. July Assistant source code remains MIT licensed.
