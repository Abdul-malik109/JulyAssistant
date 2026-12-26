# Privacy Policy

**Last updated: 20 December 2026**

July Assistant ("July", "the app") is a local-first Android voice assistant. This
policy explains what the app accesses, what leaves your device, and the choices you
have. July has no server, no account system, no analytics, and no advertising.

## Summary

* July does **not** collect telemetry, analytics, advertising IDs, or crash reports.
* July has **no backend**. Requests go directly from your phone to the AI provider
  whose key you configured.
* API keys are encrypted on-device with an Android Keystore-backed key.
* Audio, screenshots, and camera frames are sent to an AI provider only when needed
  to answer a request you made.
* Banking, payment, and password screens are excluded from automation, screenshots,
  and screen reading.
* Release builds do not write log files.

## Data the app accesses

July asks for permissions only to perform the actions you request. Depending on how
you use the app, it may access:

| Data | Why | Where it goes |
| :--- | :--- | :--- |
| Microphone audio | Speech recognition and voice commands | To your configured STT provider (e.g. Groq/Whisper) or processed on-device by Android Speech |
| Screen content via Accessibility | Tapping, scrolling, reading labels, and screen-aware commands | Processed on-device; screen text may be included in a request to your Brain provider when needed to plan an action |
| Screenshots / camera frames | Explicit visual questions ("what is on screen?", "look at this") | The single captured image is sent to your configured vision/Brain provider |
| Contacts and call log | Matching spoken names to phone numbers | On-device only |
| Notifications | Summaries and notification-driven actions you request | On-device only |
| Clipboard | Pasting text into apps and sharing links | On-device only; writes are marked sensitive where supported |
| Files you pick | Sharing or uploading a file you selected | Only to the destination you requested |

July does **not** continuously record audio, continuously capture the screen, or
upload your screen in the background.

## API keys and credentials

Keys are stored in encrypted DataStore using Tink with an Android Keystore master
key. They are used only to authenticate requests to the provider you selected. They
are never sent to July, never embedded in the APK, and never written to logs. Legacy
plaintext entries are migrated and deleted. If encryption fails or data is corrupt,
July discards the affected entry and asks you to re-enter the key.

## Third-party services

When you configure a provider, your request is sent to that provider under its own
privacy policy. Depending on your configuration this may include:

* Groq
* OpenAI
* Anthropic
* Google Gemini / Google AI Studio
* OpenRouter
* Any OpenAI-compatible endpoint you add yourself

July does not control these providers. Review their policies before sending personal
data. Local commands (torch, volume, brightness, alarms, timers, app launching, and
similar actions) work without contacting any provider.

## Data retention

* July keeps no server-side data, so there is nothing for July to retain or delete.
* On-device settings and encrypted keys remain until you clear app data or uninstall
  the app.
* Provider-side retention is governed by the provider you chose.
* Release builds keep no log files. There is no in-app history or chat archive.

## Security

Secrets are encrypted at rest, cleartext network traffic is disabled, only system
CAs are trusted, Settings screens use `FLAG_SECURE`, Android backup is disabled, and
sensitive financial screens are blocked. See [SECURITY.md](SECURITY.md) for details
and for how to report a vulnerability.

## Children

July is not directed at children under 13 and does not knowingly collect personal
information from them.

## Your choices

* Use local commands and on-device STT/TTS without any cloud key.
* Remove a key at any time in **Settings**; the encrypted entry is deleted.
* Clear all app data or uninstall the app to remove everything stored on-device.
* Disable the accessibility service, microphone, camera, contacts, or notification
  access in Android Settings at any time.

## Changes

Material changes to this policy will be reflected in this file and in the app's
release notes. The "Last updated" date above will change.

## Contact

Open an issue at <https://github.com/Abdul-malik109/JulyAssistant/issues> for privacy
questions that do not contain personal data. For security reports, follow
[SECURITY.md](SECURITY.md) instead of opening a public issue.


## Voice Models, Cloned Voices & Cloud TTS API
- Downloaded STT/TTS model weights (`files/models/`) and cloned voice clips (`files/voices/`) stay strictly on-device and are excluded from Android cloud backups and device transfers.
- Cloned voice clips are never uploaded anywhere and are used only by Offline Multilingual Pocket TTS.
- When you explicitly choose **Cloud TTS API (BYOK)**, only the reply text to be spoken is sent over HTTPS to the endpoint you configure. No Android OS SpeechRecognizer or system TextToSpeech fallback is used.
