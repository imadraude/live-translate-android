# Live Translate for Android

**English** | [Українська](README.uk.md)

Real-time voice dubbing and floating subtitles for any Android media app, powered by [Gemini Live Translate](https://aistudio.google.com/docs/live-api/live-translate).

Watch videos, streams, or lectures in another language without leaving your player — Live Translate listens to internal playback audio, automatically lowers the original track while speaking, and overlays clean floating captions.

<p>
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22ua.livetranslate.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fimadraude%2Flive-translate-android%22%2C%22author%22%3A%22imadraude%22%2C%22name%22%3A%22Live%20Translate%22%7D">
    <img src="docs/assets/badge_obtainium.png" alt="Get it on Obtainium" height="54">
  </a>
</p>

## Highlights

- **Real-time voice dubbing + floating subtitles** powered by `gemini-4-live-translate` (16 target languages, automatic speaker voice matching or preset voices).
- **Automatic original audio ducking** via Android `DynamicsProcessing` with smooth recovery and adjustable levels.
- **No microphone recording or screen frames** — captures only internal app playback audio (`AudioPlaybackCapture`).
- **Floating controls & Quick Settings tile** — drag subtitles or the pause/resume bubble anywhere; long-press the bubble to return to the app.
- **Smart silence handling** — stops streaming after 15 s of silence and disconnects after 60 s to save API quota and battery.
- **Private by design** — no analytics, no backend server, no cloud backup; your Gemini API key stays encrypted in Android Keystore.
- **English & Ukrainian UI** with Android 13+ per-app language support.

## Install & Auto-Update with Obtainium (Recommended)

Signed APKs are published automatically to GitHub Releases. [Obtainium](https://github.com/ImranR98/Obtainium) installs and updates Live Translate in place while preserving both your saved API key and your `DUMP` permission:

- **One-tap add:** tap the **Get it on Obtainium** badge above and confirm the import dialog in Obtainium.
- **Manual add:** open **Obtainium** → **Add App**, paste the URL below, and tap **Add** → **Install**:
   ```text
   https://github.com/imadraude/live-translate-android
   ```

> **Tip:** If you already use Shizuku, enable **Use Shizuku** in Obtainium settings for one-tap background updates.

Or download `LiveTranslate.apk` directly from the [latest GitHub Release](https://github.com/imadraude/live-translate-android/releases/latest) (signing certificate SHA-256: `7931e89e060baf03ee31ea39765dadf4778a4063b3786f5f7f467d1467960316`).

## First-Time Setup

1. **Add your Gemini API key:** Tap **+ Key** and paste a personal key from [Google AI Studio](https://aistudio.google.com/apikey).
2. **Grant `DUMP` once** (used locally to identify the active media player and attach volume ducking):
   - Via **Shizuku / Termux** (you can copy the exact command inside the app):
     ```sh
     rish -c 'pm grant ua.livetranslate.app android.permission.DUMP'
     ```
   - Or via **ADB** from a computer:
     ```sh
     adb shell pm grant ua.livetranslate.app android.permission.DUMP
     ```
   - To revoke it at any time:
     ```sh
     rish -c 'pm revoke ua.livetranslate.app android.permission.DUMP'
     ```
3. **Allow display over video:** Tap **Allow display over video** to show floating subtitles and the quick-pause bubble on top of other apps.
4. **Start translating:** Pause other background players, tap **Start translating**, confirm Android's capture prompt, and press play in your video app.

## How Player Detection & Ducking Work

Android's media-capture dialog does not tell third-party apps which player you selected. Live Translate reads `dumpsys media.audio_flinger` locally (triggered by Android's `AudioPlaybackCallback`) to detect the single active media app in your current profile and attach `DynamicsProcessing` to its audio sessions.

- If multiple players are playing at once, Live Translate waits until only one stays active.
- The detected app name appears in the app and notification before audio starts streaming to Gemini.
- Once locked in, the player stays fixed for the session — stop and start again to switch apps.
- Some protected players or audio outputs may block `AudioPlaybackCapture` or `DynamicsProcessing`. See [Android's AV capture docs](https://developer.android.com/media/platform/av-capture) for platform limits.

## Privacy & Security

See [PRIVACY.md](PRIVACY.md) for full details. In short:

- Audio streams directly from your device to Google's Gemini API using your own API key.
- Neither audio nor transcripts are written to disk.
- Your API key is encrypted with AES-256-GCM in Android Keystore, and cloud backup / device transfer are explicitly disabled.
- `dumpsys` output is parsed in memory only and never logged, saved, or sent anywhere.

## Building & Development

Requirements: **JDK 21**, **Android SDK 36**, **Build-Tools 36.0.0**.

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

- Architecture overview: [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md)
- Cloud dev environment & CI details: [`docs/CLOUD_SETUP.md`](docs/CLOUD_SETUP.md)
- Pushing a version tag matching `versionName` (e.g. `v1.3`) automatically runs tests, lint, R8 release build, verifies the signing certificate SHA-256, and publishes `LiveTranslate.apk` + `LiveTranslate.apk.sha256` to GitHub Releases.

## License

[MIT](LICENSE)
