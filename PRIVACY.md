# Privacy Policy

Live Translate is an open-source, client-only Android application with no developer backend, analytics, crash reporting SDKs, or advertising libraries.

## Data Handled by the App

1. **Playback Audio**
   - Captured solely while an active translation session is running, using Android's `AudioPlaybackCapture` API filtered to the detected media player's UID.
   - Streamed directly over encrypted WebSocket (`wss://`) to Google's Gemini API (`generativelanguage.googleapis.com`) using your own API key.
   - Never recorded to storage and never sent to any third-party server.
   - Microphone audio and screen video frames are never accessed.

2. **Gemini API Key**
   - Entered by you and encrypted locally using AES-256-GCM backed by Android Keystore.
   - Excluded from Android cloud backups and device-to-device data transfers (`allowBackup="false"`, `fullBackupContent="false"`, `dataExtractionRules`).
   - Sent only in the `x-goog-api-key` header to `generativelanguage.googleapis.com`.
   - Can be deleted at any time via **Key → Remove saved key**, which also removes the Keystore key alias.

3. **Local System Diagnostics (`DUMP` Permission)**
   - If you grant `android.permission.DUMP` via Shizuku or ADB, the app locally inspects `dumpsys media.audio_flinger` output in memory to identify active media playback sessions for auto-detection and volume ducking.
   - This output is never persisted, logged, or transmitted over the network.

4. **Preferences**
   - UI preferences (language, volume sliders, subtitle size/opacity, model/voice choice) are stored locally in private `SharedPreferences`.

## Third-Party Processing

Because audio is sent directly to the Gemini API under your personal API key, Google's [Gemini API Terms of Service](https://ai.google.dev/gemini-api/terms) and Privacy Policy govern how Google processes your requests. Avoid translating confidential or sensitive audio.
