# July Assistant — Project Rules & Context

## Overview & Hardware Target
- **Project:** July Assistant (`com.july.assistant`), a GitHub-ready, open-source Android voice assistant built with Kotlin and Jetpack Compose inside `E:\AndroidProjects\JulyAssistant\AndroidApp`.
- **Target Device:** 4 GB RAM Android smartphone (API 26+).
- **Strict Size & RAM Constraints:** Keep the debug APK around ~63–67 MB. NEVER add heavy offline Qwen models, and NEVER delete or alter `needle3.cact` or `Sherpa-ONNX` offline model assets.

## Architecture
- **Universal 3-Slot BYOK (`Byok.kt`, `ApiKeys.kt`, `Brain.kt`):**
  1. **Brain (LLM):** Supports OpenAI-compatible (`/chat/completions`), Anthropic (`/v1/messages`), and Google Gemini (`:generateContent`) wire formats, with `needle3.cact` as the offline fallback.
  2. **STT (Ears):** OpenAI-compatible Whisper (`whisper-large-v3-turbo` / `whisper-1`) with on-device Android Speech fallback.
  3. **TTS (Voice):** `Sherpa-ONNX` offline neural TTS, OpenAI-compatible TTS, or Android built-in TTS.
- **Zero-Token Local Routing (`LocalCommands.kt`):** Instant hardware toggles, alarms, timers, media controls, and `"turn off July"` execute locally without calling cloud LLMs.
- **Accessibility & System Control (`JulyAccessibilityService.kt`, `AutomationLogic.kt`, `QuickSettingsController.kt`):** Handles UI tree tapping/scrolling, Echo Music & YouTube playback, Voice Recorder handoff, Google Drive multi-account switching & public link sharing, and Quick Settings hardware toggles.
- **Verified playback baseline (do not regress):** Echo Music song/playlist playback was confirmed working end-to-end. All injected taps must go through `JulyAccessibilityService.dispatch()`, which must delegate to `super.dispatchGesture(gesture, null, null)` — a self-call caused an infinite recursion (`StackOverflowError: stack size …KB`) where the ring appeared but no tap landed.

## Non-Negotiable Rules
1. **Safety (`ActionPolicy.kt`):** Never bypass banking, UPI, payment, or password screen blocks, and keep Android Keystore encryption intact.
2. **No Snake_Case Speech:** Spoken responses (`AssistantService.describe()`) must use natural English labels (e.g., `"battery saver"`, never `"battery_saver"`).
3. **No Startup Side Effects:** Never modify `Settings.System` (brightness, auto-rotate) during app startup or service initialization.
4. **Verification:** After every code change, run `./gradlew.bat :app:testDebugUnitTest`, `./gradlew.bat :app:lintDebug`, and `./gradlew.bat :app:assembleDebug` from `AndroidApp/` using `JAVA_HOME='E:\Android\Android Studio\jbr'`.