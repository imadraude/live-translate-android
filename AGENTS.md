# AGENTS.md — Live Translate для Android

Інструкції для розробників та AI-агентів, які продовжують розробку проєкту на хмарному ПК.

## Коротко про проєкт

- **Package / Application ID:** `ua.livetranslate.app`
- **Поточна версія:** `1.2` (`versionCode = 3`, `minSdk = 29`, `targetSdk = 36`, `compileSdk = 36`)
- **Стек:** Kotlin `2.2.10`, AGP `9.2.1`, Gradle `9.4.1`, Jetpack Compose BOM `2026.02.01`, Coroutines `1.10.1`, OkHttp `4.12.0`, Gson `2.11.0`, JUnit 4.
- **Призначення:** синхронний переклад мовлення з одного активного медіазастосунку через WebSocket API Gemini Live Translate (`gemini-4-live-translate`, резервна `gemini-3.5-live-translate-preview`) з озвучкою, живими субтитрами поверх відео й приглушенням оригіналу (`DynamicsProcessing`).

## Карта файлів

| Файл | Відповідальність |
| --- | --- |
| `app/src/main/java/ua/livetranslate/app/App.kt` | `Application`, `MutableStateFlow` для `Options` і `Status`, `SharedPreferences`, шифрування API-ключа через `AndroidKeyStore` (`AES/GCM/NoPadding`). |
| `app/src/main/java/ua/livetranslate/app/MainActivity.kt` | Єдиний екран Jetpack Compose, налаштування, діалог API-ключа, запити дозволів (`RECORD_AUDIO`, `POST_NOTIFICATIONS`, `MediaProjection`, overlay). |
| `app/src/main/java/ua/livetranslate/app/TranslateService.kt` | Foreground service (`mediaProjection\|mediaPlayback`), `TranslateTile` (Quick Settings), координація `awaitSource`, `Live`, `SourceMixer`, `capture`, `Speaker`, `Overlay`. |
| `app/src/main/java/ua/livetranslate/app/Source.kt` | Автопошук активного плеєра (`awaitSource`, таймаут 60 с, підтвердження 1.4 с). |
| `app/src/main/java/ua/livetranslate/app/Mix.kt` | Чиста бізнес-логіка (покривається JVM-тестами): парсер `dumpsys media.audio_flinger` (`Sessions`), `SinglePlayer`, `Options.sourceLevel`, `decibels`, `Fade`, `InputLevel`. |
| `app/src/main/java/ua/livetranslate/app/SourceMixer.kt` | Читання `dumpsys media.audio_flinger` (вимагає `DUMP`), керування ефектами `DynamicsProcessing` для приглушення оригіналу й компенсація вхідного рівня (`InputLevel`). |
| `app/src/main/java/ua/livetranslate/app/Audio.kt` | Захоплення `AudioPlaybackCaptureConfiguration` за UID (16 kHz mono PCM16, фрейми по 100 мс / 3200 байтів) та відтворення озвучки `Speaker` (24 kHz mono PCM16, `ALLOW_CAPTURE_BY_NONE`). |
| `app/src/main/java/ua/livetranslate/app/Protocol.kt` | Формування `setup` / `realtimeInput` / `audioStreamEnd` JSON, парсинг відповідей Gemini (`Protocol.Reply`), `SilenceGate` (15 с `END`, 60 с `CLOSE`, 1 с буфер пробудження). |
| `app/src/main/java/ua/livetranslate/app/Live.kt` | WebSocket-клієнт `BidiGenerateContent` на OkHttp, стан і таймери в головному потоці (`Handler(Looper.getMainLooper())`), ротація сесії по `GoAway` (35 с або `turnComplete`), ретраї з експоненційною затримкою. |
| `app/src/main/java/ua/livetranslate/app/Overlay.kt` | Системні оверлеї (`TYPE_APPLICATION_OVERLAY`): перетягувана плаваюча кнопка паузи й блок субтитрів (до 3 рядків). |
| `app/src/test/java/ua/livetranslate/app/MixTest.kt` | Юніт-тести `Sessions`, `SinglePlayer`, `sourceLevel`, `Fade`, `InputLevel`. |
| `app/src/test/java/ua/livetranslate/app/ProtocolTest.kt` | Юніт-тести `Protocol` і `SilenceGate`. |

Детальний технічний опис: `docs/ARCHITECTURE.md`. Інструкція налаштування хмарного ПК: `docs/CLOUD_SETUP.md`.

## Команди збірки та тестів (хмарний ПК)

```sh
# Одноразова ініціалізація SDK 36 на чистій Linux VM
./scripts/bootstrap-cloud.sh

# Юніт-тести + debug APK
./gradlew testDebugUnitTest assembleDebug

# Релізний непідписаний APK (підпис виконує CI або sign-release.sh)
./gradlew assembleRelease
```

## Релізи та підпис APK

- **Ніколи не комітьте** `*.p12`, `*.jks`, `*.keystore`, файл `pass`, `local.properties`, API-ключі чи зібрані APK.
- Бойовий ключ підпису (SHA-256 сертифіката `7931e89e060baf03ee31ea39765dadf4778a4063b3786f5f7f467d1467960316`) зберігається в GitHub Actions Secrets (`SIGNING_KEYSTORE_BASE64`, `SIGNING_KEYSTORE_PASSWORD`).
- Щоб випустити нову версію з хмарного ПК:
  1. Збільшити `versionCode` та оновити `versionName` у `app/build.gradle.kts` (наприклад, `versionCode = 4`, `versionName = "1.3"`).
  2. Переконатися, що `./gradlew testDebugUnitTest assembleDebug assembleRelease` проходить чисто.
  3. Закомітити й запушити тег `v1.3` (`git tag v1.3 && git push origin main --tags`).
  4. CI (`.github/workflows/android-apk.yml`) перевірить збіг тегу з `versionName`, прожене тести, підпише `LiveTranslate.apk`, перевірить відбиток сертифіката й створить GitHub Release.

## Критичні інваріанти (не зламати)

1. **Без петлі зворотного зв’язку (audio feedback loop):** `Speaker` зобов’язаний мати `AudioAttributes.ALLOW_CAPTURE_BY_NONE`, а в `AndroidManifest.xml` має лишатися `android:allowAudioPlaybackCapture="false"`.
2. **Потокобезпечність `Live`:** усі виклики `Live.frame()`, `connect()`, `close()` і колбеки сокета виконуються на головному потоці (`Looper.getMainLooper()`). Події від закритих сокетів відфільтровуються перевіркою `socket === webSocket`.
3. **Парсер `dumpsys media.audio_flinger` (`Sessions.byOwner`):** розрахований на формат таблиці Android 17 (`Client(pid/uid)`, `Session`, `Usg`, `ST`). Будь-які зміни регулярного виразу обов’язково покривати новими кейсами в `MixTest.kt`.
4. **Приватність:** `android:allowBackup="false"`, `android:usesCleartextTraffic="false"`, аудіо й транскрипти не пишуться на диск, ключ Gemini шифрується тільки через `AndroidKeyStore`.
5. **Чиста логіка — у JVM-тести:** нову логіку парсингу, таймерів, мікшування чи протоколу виносьте без Android-залежностей і покривайте тестами в `app/src/test/`.
