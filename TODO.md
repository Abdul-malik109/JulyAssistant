# July Assistant — TODO / handoff

This file is the working backlog and the handoff guide for anyone (human or
model) continuing the project. Read `README.md` for the architecture first.

Legend: **P0** must happen before daily use · **P1** important · **P2** nice to
have · **P3** later.

---

## Current state

- Debug build passes: `gradlew.bat :app:assembleDebug`
- Unit tests pass: `gradlew.bat :app:testDebugUnitTest`
- Groq `openai/gpt-oss-120b` verified with the configured key: tool calls and
  safety refusals work.
- Android lint passes: `gradlew.bat :app:lintDebug`
- No device/emulator run yet (arm64 APK, x86_64 emulator only).
- Committed as `dc8b7ee` ("Complete July Assistant: voice control with hard
  safety policy"). Start any new work from that commit.

---

## P0 — verify it on the real phone

1. **Install and smoke-test**
   - `adb install -r AndroidApp/app/build/outputs/apk/debug/app-debug.apk`
   - Open the app, grant mic/notifications/contacts/phone.
   - Enable **July Assistant Access** in accessibility settings.
   - Confirm the three status chips turn on and the model finishes loading.
2. **Verify the on-device models**
   - Watch logcat tag `JulyAssistant` and `JulyAccessibility`.
   - Confirm `needle3.cact` + `whistle.cact` load and `nativeInit` succeeds.
   - If init fails, check whether the fallback four-tool init is used.
3. **Transcription accuracy**
   - Test 20 short commands in normal room noise.
   - Tune `KEYWORDS`, VAD threshold (`noise * 2.5`, floor 350), silence frames
     (30) and pre-roll (15) in `AssistantService.captureLoop`.
4. **Accessibility taps**
   - Test `open_app`, `click_text`, `type_text`, back/home/scroll.
   - Confirm taps are refused inside a banking app (install one test app if
     needed) and on a password field.
5. **Groq path**
   - Toggle cloud on and off, verify fallback when airplane mode is on.
   - Check `groqHistory` behaviour across follow-up commands.
6. **WhatsApp send** — the riskiest flow:
   - Existing chat on the home list.
   - Chat that only appears in search.
   - Contact name with an emoji or a phone number instead of a saved name.
   - Slow phone / cold-start WhatsApp.
7. **Calls** — `call_contact`, `answer_call`, `decline_call` on the actual
   Samsung in-call UI (package names may differ).
8. **Lock-screen behaviour** — commands should be refused except answering or
   declining a call; verify `"stop"` still works.

**Acceptance:** all of the above work twice in a row without rebooting the
service, and the safety refusals are reproduced.

---

## P1 — safety hardening (the product promise)

9. **Custom PIN / OTP pads**
   - Detect grids of digit buttons, labels like "Enter 4-digit", "Enter
     passcode", "Enter MPIN", "Aadhaar", "Card details".
   - Block *all* interaction, not just typing, on such screens.
10. **Device-lock + secure windows**
    - `KeyguardManager.isKeyguardLocked` is already used for actions.
    - Consider refusing when `AccessibilityNodeInfo` content is unavailable
      (`FLAG_SECURE` apps) rather than guessing.
11. **Per-app policy profiles**
    - Add a `PolicyProfile` for WhatsApp/Chrome/Settings/YouTube so a chat that
      mentions "send money" does not over-block normal taps.
    - Add a user-visible "protected apps" list.
12. **Confirmation UX**
    - Currently a spoken yes/no with a 20 s timeout.
    - Add an on-screen confirmation dialog overlay or notification action so a
      silent setting cannot make July act without feedback.
    - Consider requiring a device biometric (`BiometricPrompt`) for calls to
      sensitive-but-allowed operations.
13. **Prompt-injection resistance**
    - Screen text is untrusted but currently only used locally for policy.
    - If screen text is ever sent to Groq, sanitise and delimit it explicitly.
14. **Groq key storage**
    - Move the key out of `BuildConfig` into encrypted preferences entered in
      the UI, or accept the personal-device risk explicitly.
    - Add a "test key" button and clear error messages for 401/429.
15. **Sensitive package list**
    - Expand for Indian banking/UPI/broker apps (SBI, HDFC, ICICI, Axis, Kotak,
      IDFC, Jupiter, Fi, Slice, Groww, Zerodha, etc.).
    - Prefer a maintained JSON asset or Settings screen over hardcoded strings.

---

## P1 — reliability

16. **WhatsApp state machine**
    - Replace remaining sleeps with event/state waits.
    - Verify the chat title more strictly (toolbar node).
    - Handle "Message yourself", groups, and archived chats.
    - Handle "Send" failing, attachment sheets, and disappearing-message dialogs.
17. **Click disambiguation**
    - Rank candidates by exact text > view id > bounds > partial match.
    - Avoid tapping status-bar/notification rows.
    - Confirm after a tap that the screen actually changed (optional).
18. **Contact disambiguation**
    - If multiple contacts match, ask "Which one: A or B?".
    - Prefer starred/frequently contacted numbers.
    - Handle contacts permission denied gracefully (already partly done).
19. **Search results**
    - `open_search_result` uses "longest text" heuristics; test on Chrome and
      YouTube and replace with a result-container heuristic.
20. **Wake word**
    - Current regex on the transcript wakes on "in July" and misses quiet
      speech. Options: a tiny KWS model (Porcupine/openWakeWord) or a
      press-to-talk mode.
    - Add a visible listening indicator that reliably matches the audio state.
21. **Battery and lifecycle**
    - Add optional "push to talk" and "listen only while screen on".
    - Handle audio focus, Bluetooth headsets, and phone calls interrupting the
      mic cleanly.
    - Restart capture if `AudioRecord` dies.
22. **Settings persistence and defaults**
    - Decide whether wake word should default on or off.
    - Add "auto-start on boot" (needs `BOOT_COMPLETED` + FGS restrictions).
    - Add an onboarding screen that explains accessibility risk in plain words.

---

## P2 — features that make it feel complete

23. **Notifications**: read aloud, reply by voice (`NotificationListenerService`).
24. **Alarms/timers/calendar**: `AlarmClock`, `CalendarContract`, reminders.
25. **Maps/navigation**: "navigate home", "find petrol pump nearby".
26. **Media**: play/pause/next, Spotify/YouTube Music intents.
27. **Messages beyond WhatsApp**: SMS (`SmsManager`), Telegram intents.
28. **Settings shortcuts**: Wi-Fi, Bluetooth, torch, brightness, DND (with
    confirmation for anything security-relevant).
29. **Multi-step commands**: "open YouTube and search X and play the first
    result" with verification between steps.
30. **Conversation memory for the local model** (Groq already has 3 turns).
31. **Hindi/Hinglish support** and language selection (Whistle supports several
    languages; check `needle_transcribe` docs in `cpp/needle.h`).
32. **Home-screen widget / quick-settings tile** for start/stop.
33. **Custom wake phrase** ("Hey July" alternatives).
34. **Voice feedback preferences** (short vs verbose, silent confirmations).

---

## P2 — quality

35. **Instrumented tests** on a real device (Accessibility + Compose UI).
36. **More unit tests** for `ActionPolicy`, `ToolRegistry` schema validity, and
    argument cleaning.
37. **Release build**
    - Generate a keystore, enable minify/R8, re-check the `NeedleBridge` keep
      rule (`src/main/keepRules/rules.keep`).
    - Verify the APK still loads native models after shrinking.
38. **Crash/error reporting** locally (file) rather than a cloud SDK.
39. **Audit log** retention/export/clear-on-exit options.
40. **Localisation** of UI strings (`strings.xml` currently has only a few).
41. **Accessibility config review** — currently a fixed package list plus
    dynamic `allowPackage`; document and test the boundary.
42. **Battery profiling** with Android Studio profiler while listening for an
    hour.

---

## P3 — longer-term ideas

43. Fine-tune Needle or swap to a stronger on-device model for intent accuracy.
44. Fully offline mode guarantee: remove `INTERNET` from a "private" flavor.
45. Per-app "skills" with declarative YAML/JSON instead of hand-written code.
46. Multi-language TTS + STT.
47. Wear OS companion.
48. Root-only advanced actions (explicitly opt-in, never default).
49. On-device semantic search over the audit log.
50. A "dry-run" mode that speaks what it *would* do without touching the screen.

---

## Safety invariants — do not regress

- Never type into `isPassword` / password input types.
- Never open or interact with a package in `SENSITIVE_PACKAGES` or matching the
  sensitive fragments.
- Never tap `pay`, `pay now`, `transfer`, `send money`, `place order`,
  `checkout`, `add beneficiary`, `scan QR`, or a `pay ₹…` label.
- Every `send_whatsapp_message` and `call_contact` must be confirmed.
- Payment/credential screens must be detected from visible text before any tap
  or type.
- Actions are refused while the device is locked (except answering/declining a
  call).
- The LLM is never trusted; `ActionPolicy` is the authority.
- Audit and settings stay local; no screen content or audio goes to Groq.

---

## Handoff notes

- **Where to add a tool:** add a `ToolSpec` in `ToolRegistry.ALL`, implement it
  in `AssistantService.executeAction`, add any dynamic risk check in
  `evaluate`, and add accessibility primitives in `JulyAccessibilityService`.
- **Where to add a safety rule:** `ActionPolicy.kt`. Keep the policy pure Kotlin
  so it stays unit-testable (see `ActionPolicyTest.kt`).
- **Where the conversation state lives:** `AssistantService.handleVoiceInput`
  (wake word → pending confirmation → command), `handleResponse` (risk/confirm),
  `runCalls` / `executeAction` (execution).
- **Where the UI state lives:** `AssistantState` flows; the service updates them.
- **Build:** set `JAVA_HOME` to `E:\Android\Android Studio\jbr`; the toolchain is
  pinned in `gradle.properties`.
- **Model files:** `app/src/main/assets/needle3.cact` (text/tools) and
  `whistle.cact` (speech); originals are in `models/needle-android/`.
- **Do not commit** `local.properties` (contains `groqApiKey`) or the `.venv`.
- **Test before claiming done:** at minimum `assembleDebug`,
  `testDebugUnitTest`, and a physical-phone pass of P0.

---

## Known bugs / sharp edges to check first

- `AssistantService.typeTextForced` and `waitForEditable` are now unused after
  the WhatsApp flow moved to `typeWhatsAppMessage` / `waitForWhatsAppMessageBox`;
  remove or reuse them.
- `speakReplies = false` also silences the yes/no confirmation. Safety prompts
  should probably ignore that setting.
- `isAwake` is initialised from the wake-word setting only at model load; if the
  setting is toggled while running, the first command may bypass the gate until
  the next `afterCommand`.
- `resolveApp` can match an app by a very short query (`"go"` → "Google"?) and
  does not disambiguate multiple matches; add a confirmation when the score is
  close.
- `readScreenTexts` filters out strings shorter than 15 chars, so short UI
  choices may not be read.
- The call UI package names vary by OEM; verify on the actual phone.
- Native models are x86-incompatible; do not try to run on the default emulator.
- `ToolRegistry.needleJson` has 12 tools; if `needle_init` fails, the fallback
  uses 4. Log which path is taken.
