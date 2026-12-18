<div align="center">

# 🎙️ July Assistant

**Lightweight, autonomous Android voice assistant with universal 3-Slot BYOK AI routing, zero-token local execution, and full UI automation — engineered for 4 GB RAM devices.**

[![Android](https://img.shields.io/badge/Platform-Android%20(API%2026%2B)-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://github.com/Abdul-malik109/JulyAssistant)
[![Kotlin](https://img.shields.io/badge/Language-Kotlin%20%2B%20Compose-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)](https://github.com/Abdul-malik109/JulyAssistant)
[![APK Size](https://img.shields.io/badge/APK%20Size-~12%20MB-00B4D8?style=for-the-badge)](https://github.com/Abdul-malik109/JulyAssistant)
[![BYOK](https://img.shields.io/badge/AI%20Routing-OpenAI%20%7C%20Anthropic%20%7C%20Gemini-FF6B6B?style=for-the-badge)](https://github.com/Abdul-malik109/JulyAssistant)
[![Offline TTS](https://img.shields.io/badge/Offline%20Voice-Sherpa--ONNX-F59E0B?style=for-the-badge)](https://github.com/Abdul-malik109/JulyAssistant)

</div>

---

## 📋 Overview

**July Assistant** turns any Android smartphone (including 4 GB RAM hardware) into a hands-free voice agent capable of controlling hardware switches, navigating apps, managing Google Drive, handling phone calls, and answering questions in English or Tamil/Tanglish.

Unlike assistants locked to a single cloud vendor, July uses a **Universal 3-Slot Bring-Your-Own-Key (BYOK)** architecture—plug in API keys from **Groq**, **OpenAI**, **Anthropic**, **Google Gemini**, **OpenRouter**, or any future OpenAI-compatible endpoint with zero code changes. Deterministic **0-token local commands** handle hardware and app actions, and `Sherpa-ONNX` provides offline neural text-to-speech. There is no bundled offline LLM: cloud answers need a key, while local commands keep working without one.

---

## 🏗️ System Architecture

```mermaid
flowchart TD
    User([🗣️ Voice / Quick Command]) --> EchoGate[Acoustic Echo Canceler & Media Gate]
    EchoGate --> LocalRouter{0-Token Local Command?}
    LocalRouter -- Yes --> InstantExec[⚡ Instant Hardware / App Execution]
    LocalRouter -- No --> STT[Slot 2: STT Engine\nWhisper / Android Speech]
    STT --> Brain[Slot 1: Brain LLM\nOpenAI-Compat / Anthropic / Gemini]
    Brain --> Policy{ActionPolicy Safety Gate\nBlocks UPI, Banking & Passwords}
    Policy -- Safe --> Exec[Accessibility UI Automation & System Intents]
    Policy -- Sensitive --> Confirm[🗣️ Spoken User Confirmation]
    Exec --> TTS[Slot 3: TTS Voice Output\nSherpa-ONNX / OpenAI TTS / Android TTS]
```

---

## ✨ Core Capabilities

| Category | What July Can Do | Execution Mode |
| :--- | :--- | :--- |
| **Universal 3-Slot BYOK** | Plug in any **Brain** (OpenAI, Groq, Anthropic, Gemini, Custom), **STT** (Whisper / On-Device), and **TTS** (Sherpa-ONNX / Cloud / System) key | Encrypted via Android Keystore |
| **Zero-Token Local Control** | Torch, battery percentage, media play/pause/next, volume, brightness, ringer mode, alarms, timers, screenshots, and full shutdown | `0 ms` / `0 API Tokens` |
| **Messaging & Calls** | Phonetic + call-log contact matching, duplicate disambiguation, WhatsApp auto-send, incoming call answering + speakerphone | Accessibility + `TelecomManager` |
| **App & Media Automation** | Launch any installed app dynamically, play tracks in **Echo Music** or **YouTube**, in-app search (Instagram/Google), and image downloads | Dynamic `PackageManager` + UI Tree |
| **Google Drive Workflows** | Scrollable multi-account switching (by name or email), Drive file search, public link access (`Anyone with the link`), and WhatsApp sharing | Accessibility + Clipboard Routing |
| **Voice Recorder Handoff** | Opens Voice Recorder, pauses July's mic during recording (`Recorder Active` pill), saves/renames/deletes recordings, and resumes with witty remarks | `AudioRecordingCallback` |
| **Quick Settings & Hardware** | Wi-Fi connect/disconnect, Personal Hotspot toggle/password/device limit, Location, Battery Saver, Dark Mode, QR Scanner, and single/all Recents cleanup | System Settings + Accessibility |
| **Strict Privacy & Safety** | Hard-blocks automation, screenshots, and screen reading inside banking, UPI, payment, and password screens | `ActionPolicy.kt` |

---

## 🚀 Quick Start

### 1. Prerequisites
* **Android Device:** Android 8.0+ (API 26+), tested on 4 GB RAM devices
* **Build Tools:** Android Studio Ladybug+ or JDK 17 + Android SDK
* **API Keys (Required for AI answers):** Free or paid key from [Groq](https://console.groq.com/), [OpenAI](https://platform.openai.com/), [Anthropic](https://console.anthropic.com/), or [Google AI Studio](https://aistudio.google.com/). Local hardware/app commands and offline Sherpa TTS work without any key.

### 2. Clone & Build
```bash
git clone [https://github.com/Abdul-malik109/JulyAssistant.git](https://github.com/Abdul-malik109/JulyAssistant.git)
cd JulyAssistant/AndroidApp
./gradlew assembleDebug
```
Install the generated APK (`app/build/outputs/apk/debug/app-debug.apk`) on your phone:
```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 3. First-Time Phone Permissions
1. **Accessibility Service:** Open **Settings → Accessibility → July Assistant Access** and turn it **ON** (enables UI tapping, scrolling, and Quick Settings automation).
2. **Modify System Settings:** Grant **Allow modify system settings** for direct brightness and screen timeout writes.
3. **Do Not Disturb Access:** Grant **Do Not Disturb access** so July can switch the phone to **Silent / Mute** mode.
4. **Configure 3-Slot BYOK:** Open **July → Settings**, paste your **Brain**, **STT**, and **TTS** keys and tap **Test All 3 Slots**. Use **Android Speech** for on-device STT and **Sherpa-ONNX** for offline TTS. Brain and STT still need a cloud key for AI answers; local commands work without one.

---

## 💬 Example Voice Commands

```text
# Instant Local & Hardware (0 Tokens)
"Turn on torch"  |  "Set brightness to 40%"  |  "Put phone on vibrate"
"Set an alarm for 6:30 AM"  |  "Set a timer for 2 minutes"  |  "Turn off July"

# Media & Voice Recorder
"Play Gumthalakkadi Gala Gala"              # Plays in default music app (Echo Music)
"Play CJD in YouTube"                       # Routes explicitly to YouTube
"Turn on voice recorder"                    # Hands off mic & pauses July while recording
"Save recording as project notes"           # Saves file & resumes July

# Messaging, Drive & Web
"Send a message in WhatsApp to Krishna saying I reached home"
"Open Google Drive and switch account to Maxine Drew"
"Search for proposal.pdf in Drive, make it public and share it to Krishna on WhatsApp"
"Open Google and search for mountain wallpapers"  ->  "Switch to Images"
```

---

## 🗺️ Project Dashboard & Roadmap

### ✅ Completed & Working
- [x] **3-Slot BYOK Engine:** Auto-detection for `gsk_` (Groq), `sk-ant-` (Anthropic), `AIza` (Gemini), `sk-or-` (OpenRouter), and `sk-` (OpenAI) + custom Base URL & Model IDs
- [x] **4 GB RAM Optimization:** Lightweight ~12 MB footprint with `Sherpa-ONNX` offline neural TTS and Android on-device STT fallback
- [x] **Security Guardrails:** Keystore-encrypted API keys and `ActionPolicy.kt` banking/UPI/password screen protection
- [x] **Bilingual NLU:** English and Tamil/Tanglish voice command understanding
- [x] **Draggable Floating Status Pill:** Repositionable overlay so keyboard typing is never obstructed

### 🔄 In Progress / Refinement
- [ ] **OEM Switch & Media Auto-Play Polish:** Improving clickable-row switch detection across custom Android skins (Wi-Fi off, Hotspot password, Dark Mode) and exact song-title tap matching in Echo Music / YouTube
- [ ] **TypeSafe Jev (`jev-1.14.0`) Visual Co-Processor:** Integrating `Box` coordinate fallback for stubborn WebView buttons and `Choice` for on-screen `"which one is best?"` recommendations
- [ ] **GitHub Release Pipeline:** Automated signed APK builds attached to GitHub Releases

---

## 🤝 Contributing

Contributions, bug reports, and device-specific OEM accessibility fixes are welcome!
1. Fork the repository and create a feature branch (`git checkout -b feature/your-feature`).
2. Run unit tests before submitting: `./gradlew testDebugUnitTest`.
3. Open a Pull Request describing the device model and Android version tested.

## 📄 License

Distributed under the **MIT License**. See `LICENSE` for more information.
