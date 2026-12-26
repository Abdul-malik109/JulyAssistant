# Security Policy

July Assistant is a local-first Android automation app. It has no backend service, no
telemetry, no crash reporting SDK, and no analytics. This document explains how the
project handles secrets and what to do if you find a vulnerability.

## Supported versions

| Version | Supported |
| :--- | :--- |
| 1.3.x | Yes |
| Older | No |

Security fixes are applied to the latest release only.

## Reporting a vulnerability

Please **do not open a public issue for security problems**.

* Use GitHub's private vulnerability reporting:
  **Security → Advisories → Report a vulnerability**.
* If private reporting is unavailable, open a minimal issue asking for a private
  contact channel. Do not include exploit details, keys, or personal data.

Please include the app version, Android version, device model, and reproduction steps.
You can expect an acknowledgement within 7 days and a status update within 30 days.

## How secrets are stored

* API keys (Brain, STT and TTS slots) are written to **DataStore** (Preferences
  DataStore, `1.3.0`).
* Values are encrypted with **Tink** (`1.24.0`) using an AEAD stream / envelope
  encryption backed by an **Android Keystore** master key.
* The master key is generated on-device, is non-exportable, and is created with
  `setUserAuthenticationRequired(false)` so timed voice use does not require an
  unlock prompt on every request. It never leaves the device.
* Keys from the legacy `SharedPreferences("july_secrets")` store are migrated on
  first use, re-encrypted, and the legacy entries are deleted.
* There is no plaintext fallback: if the Keystore key is missing or the ciphertext
  is corrupt, the affected entries are treated as empty and the app asks the user
  to re-enter them.
* Disk access and migration run off the main thread. In-memory caching is used for
  synchronous reads.
* API keys are never printed to logs, sent to a July server, or embedded at build
  time. There is no `BuildConfig` key and no `local.properties` secret injection.

## Logging and diagnostics

* Release builds do **not** write log files.
* `DiagnosticLogger` keeps no-op API shapes and pure redaction helpers; it does not
  create files or directories.
* Crash logs, replay logs, screen-tree dumps, and debug report exports were removed.
* The app never logs API keys, authorization headers, OTPs, HTTP bodies, or raw
  screen text.

## Network security

* `res/xml/network_security_config.xml` sets `cleartextTrafficPermitted="false"`.
* Only system CAs are trusted; user-installed CAs are not trusted.
* All supported AI providers are reached over HTTPS.
* Provider requests are made directly from the device to the provider endpoint you
  configure. July does not proxy or relay them.

## Screen and camera privacy

* `ActionPolicy` classifies every tool call before execution and re-checks risky
  cases inside the accessibility service.
* Banking, UPI, payment, wallet, brokerage, and password screens are blocked from
  automation, screenshots, and screen reading.
* `pick_best_on_screen` refuses to capture or send a screen image when the current
  package or screen is classified as sensitive.
* Camera frames and accessibility screenshots are captured only for an explicit
  vision request, are size-capped, and are released immediately afterwards.
* The Settings / API-key screens set `FLAG_SECURE`, which blocks screenshots and
  screen recordings of those screens.
* Clipboard writes mark the content as sensitive where the Android version supports
  it (`ClipDescription.EXTRA_IS_SENSITIVE` on API 33+, the legacy sensitive extra on
  API 32 and below).

## App components

* The accessibility service, quick-settings tile, and notification listener are
  protected by signature-level `BIND_*` permissions.
* The widget provider is exported because Android widgets require it, but its
  `onReceive` ignores every action except `ACTION_APPWIDGET_UPDATE`.
* `android:allowBackup="false"`; backup and data-extraction rules exclude app data.
* The release build runs R8 with resource shrinking. Keep rules cover reflective
  access used by Sherpa-ONNX, `org.json`, Tink, DataStore, and JNI.

## Release signing

Release credentials are never committed. The build reads, in order:

1. Environment variables `RELEASE_STORE_FILE`, `RELEASE_STORE_PASSWORD`,
   `RELEASE_KEY_ALIAS`, `RELEASE_KEY_PASSWORD`.
2. An untracked `AndroidApp/keystore.properties`.
3. Otherwise the build produces an unsigned release APK.

Keystores, `keystore.properties`, `local.properties`, APKs/AABs, and `mapping.txt`
are gitignored.

## User responsibilities

* Treat API keys as passwords. Rotate a key immediately if it was ever committed,
  pasted into an issue, or shared in a screenshot.
* Install releases only from the official repository or a build you produced
  yourself.
* Keep Android and the app updated.
* Review the accessibility permission before enabling it. The service is what lets
  July tap, scroll, and read the current screen; it is also the most powerful
  permission the app requests.

## Out of scope

* Vulnerabilities in third-party AI providers or their SDKs.
* Attacks that require a rooted device, a malicious accessibility service, or
  physical access to an unlocked phone.
* Denial of service caused by intentionally malformed provider responses.


## STT/TTS Security Notes
- All model downloads (`ModelDownloadManager`) and Cloud TTS API requests (`CloudApiTtsEngine`) enforce HTTPS-only URLs and reject cleartext `http://`.
- Cloud TTS API keys are encrypted via Tink AEAD + DataStore + Android Keystore (`ApiKeys`) and redacted in `DiagnosticLogger` along with `Authorization`, `xi-api-key`, and `X-API-Key` headers.
- Downloaded models (`*.gguf`) and voice clips (`*.wav`, `*.mp3`) are excluded from git and Android backups.
