# Архітектура Live Translate Android

## Загальна схема потоку даних

```mermaid
flowchart LR
    A["Активний медіаплеєр (UID)"] -->|"dumpsys media.audio_flinger (DUMP)"| B["Source.kt / Sessions / SinglePlayer"]
    A -->|"AudioPlaybackCapture 16 kHz PCM16 (100 мс)"| C["Audio.kt: capture()"]
    B -->|"визначений UID"| C
    B -->|"активні audio session IDs"| D["SourceMixer.kt (DynamicsProcessing)"]
    D -->|"приглушення оригіналу (60 мс вниз / 500 мс вгору)"| A
    C -->|"InputLevel.adjust()"| D
    D -->|"компенсований PCM16"| E["Live.kt + Protocol.kt (SilenceGate)"]
    E -->|"WSS BidiGenerateContent"| F["Gemini Live Translate API"]
    F -->|"24 kHz PCM16 audio"| G["Audio.kt: Speaker (ALLOW_CAPTURE_BY_NONE)"]
    G -->|"bufferedMs -> voice()"| D
    F -->|"outputTranscription text"| H["Overlay.kt + MainActivity"]
```

## Життєвий цикл сеансу (`TranslateService`)

1. `MainActivity.begin()` перевіряє `DUMP` → запитує `RECORD_AUDIO` (і `POST_NOTIFICATIONS` на Android 13+) → запускає системний `MediaProjectionManager.createScreenCaptureIntent()`.
2. Після підтвердження запускає `TranslateService` з action `START` і передає `grant` Intent.
3. `TranslateService` одразу викликає `startForeground(..., MEDIA_PROJECTION | MEDIA_PLAYBACK)`, отримує `MediaProjection`, реєструє `MediaProjection.Callback.onStop()` і підписується на `app.options`.
4. `resume()` викликає `awaitSource()`:
   - Кожні 500 мс виконує `/system/bin/dumpsys -t 2 media.audio_flinger` через `playingSessions()`.
   - `Sessions.byOwner()` знаходить активні треки (`Active == "yes"`, `ST == "3"`, `Usg in {0, 1, e, 14}`) без змішаних власників сесій.
   - `SinglePlayer` відкидає власний UID, системні UID і чужі профілі Android (`uid % 100000 in 10000..19999`), вимагає 2 поспіль стабільні спостереження одного плеєра, після чого `awaitSource()` чекає ще 1.4 с і підтверджує той самий UID.
   - Таймаут пошуку — 60 с. Після фіксації `source` не змінюється до повної зупинки сеансу (`STOP`).
5. Зчитує розшифрований API-ключ Gemini з `App.readKey()` (`AndroidKeyStore`, `AES/GCM/NoPadding`).
6. Створює `Live` (WebSocket), `SourceMixer` (якщо є `DUMP`) та запускає `capture(projection, uid)`.
7. Пауза (`TOGGLE`) зупиняє `reader`, `SourceMixer`, `Live`, `Speaker`, але утримує `MediaProjection` та знайдений `source`, щоб миттєво відновити сеанс без повторного системного діалогу.

## Аудіоконвеєр та мікшування

- **Захоплення (`Audio.kt: capture`):** `AudioPlaybackCaptureConfiguration.Builder(projection).addMatchingUid(uid)`, 16 kHz, mono, PCM 16-bit LE. Читає рівно по 3200 байтів (100 мс) і передає на `Dispatchers.Main`.
- **Приглушення оригіналу (`SourceMixer.kt` + `Mix.kt`):**
  - Один корутин-цикл кожні 1.2 с сканує активні `audioSessionId` вибраного UID.
  - Другий цикл (20 мс під час фейду, 55 мс у стаціонарному стані) приєднує `DynamicsProcessing` до кожної сесії та плавно змінює вхідний gain через `Fade` (`60 мс` на зниження під час озвучки, `500 мс` на повернення).
  - `Options.sourceLevel(talking)`: коли озвучка вимкнена або `volume <= 0`, оригінал повертається до `100%`; під час озвучки з увімкненим `duck` береться `min(original, underVoice)`.
- **Компенсація вхідного рівня (`InputLevel`):** оскільки `DynamicsProcessing` приглушує звук до його потрапляння в `AudioPlaybackCapture`, перед `SilenceGate` та відправленням у Gemini слабкий сигнал акуратно підсилюється з обмеженням піку (`32000`, цільовий рівень `9000`) і плавною рампою на перших 160 семплах, щоб не кліпувати й не підсилювати цифровий нуль (`peak < 24`).
- **Відтворення (`Audio.kt: Speaker`):** 24 kHz, mono, PCM16, буфер каналу `Channel(32, DROP_OLDEST)`. Записує чанками по 2400 байтів (50 мс) і повідомляє `SourceMixer.voice(pendingMs)` час залишку в буфері `AudioTrack` (+160 мс запасу) для точного автоприглушення.

## Протокол Gemini Live Translate (`Protocol.kt`, `Live.kt`)

- **Ендпоінт:** `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent` з заголовком `x-goog-api-key`.
- **Моделі:** `gemini-4-live-translate` (типова), `gemini-3.5-live-translate-preview` (резервна).
- **Setup payload:** `responseModalities: ["AUDIO"]`, `translationConfig: { targetLanguageCode, echoTargetLanguage: false }`, `outputAudioTranscription: {}` і опційно `speechConfig.voiceConfig.prebuiltVoiceConfig.voiceName` (якщо порожньо — автоматичне відтворення тембру спікера).
- **`SilenceGate` (фрейм = 100 мс):**
  - Тиша визначається за середньоквадратичною потужністю (`RMS < 130`).
  - `150` тихих фреймів (15 с) → `END`: відправляє `{"realtimeInput":{"audioStreamEnd":true}}`, не шле порожнє аудіо.
  - `600` тихих фреймів (60 с) → `CLOSE`: закриває WebSocket, переходить у режим очікування (`waiting = true`), економлячи квоту.
  - У режимі тиші зберігається кільцевий буфер на 10 фреймів (1 с) — при появі звуку (`WAKE`) сокет перепідключається й одразу надсилає pre-roll історію + поточний фрейм.
- **Відмовостійкість (`Live.kt`):**
  - Таймаут хендшейку `setupComplete`: 15 с.
  - Помилки `401/403` (ключ/доступ), `400/404` (модель/голос), `429` (квота) одразу зупиняють сеанс із зрозумілим повідомленням.
  - Мережеві збої роблять до 5 повторних спроб з інтервалами `1, 2, 4, 8, 16 с`.
  - Подія `goAway` запускає планову ротацію сокета одразу після `turnComplete` або примусово через 35 с.
  - `interrupted: true` скидає `Speaker` і очищує поточний рядок субтитрів.

## Потоки й конкурентність

| Компонент | Потік / Dispatcher |
| --- | --- |
| `TranslateService` lifecycle & UI state | `Dispatchers.Main.immediate` |
| `Live` state machine & timers | `Handler(Looper.getMainLooper())` |
| `OkHttp` WebSocket callbacks | OkHttp thread → `handler.post { ... }` |
| `capture()` / `Speaker` / `SourceMixer` / `playingSessions()` | `Dispatchers.IO` |
| `Overlay` (`WindowManager`) | Main thread |

## Безпека й приватність

- API-ключ Gemini шифрується `AES/GCM/NoPadding` ключем в `AndroidKeyStore` (`alias = "gemini"`) і зберігається в `SharedPreferences("translation")` як `Base64(12-byte IV || ciphertext)`.
- `android:allowBackup="false"`, `android:usesCleartextTraffic="false"`, `android:allowAudioPlaybackCapture="false"`.
- Аудіопотоки та субтитри живуть виключно в оперативній пам’яті й не кешуються на диск.
