# Live Translate для Android

[English](README.md) | **Українська**

Жива озвучка та плаваючі субтитри для будь-якого медіазастосунку на Android на базі [Gemini Live Translate](https://aistudio.google.com/docs/live-api/live-translate).

Дивіться відео, стріми чи лекції іноземною мовою прямо у своєму плеєрі — Live Translate бере внутрішній звук відтворення, м’яко приглушує оригінал під час дубляжу й показує акуратні субтитри поверх відео.

<p>
  <a href="https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22ua.livetranslate.app%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Fimadraude%2Flive-translate-android%22%2C%22author%22%3A%22imadraude%22%2C%22name%22%3A%22Live%20Translate%22%7D">
    <img src="docs/assets/badge_obtainium.png" alt="Отримати через Obtainium" height="54">
  </a>
</p>

## Можливості

- **Живий голосовий переклад і субтитри** на базі `gemini-4-live-translate` (16 мов перекладу, автоматичне відтворення тембру мовця або готові голоси).
- **Автоприглушення оригіналу** через Android `DynamicsProcessing` із плавним поверненням гучності й окремими повзунками.
- **Без запису мікрофона й кадрів екрана** — захоплюється лише внутрішній звук відтворення (`AudioPlaybackCapture`).
- **Плаваюча кнопка та плитка швидких налаштувань** — перетягуйте субтитри й кнопку паузи куди зручно; довгий натиск на кнопку повертає в застосунок.
- **Економія квоти й батареї** — передавання зупиняється через 15 с тиші, а з’єднання закривається через 60 с.
- **Приватність** — без аналітики, сторонніх серверів і хмарного бекапу; ключ Gemini шифрується в Android Keystore.
- **Український та англійський інтерфейс** із підтримкою вибору мови окремо для застосунку на Android 13+.

## Встановлення та автооновлення через Obtainium (рекомендовано)

Релізи публікуються на GitHub із підписаним APK, тож [Obtainium](https://github.com/ImranR98/Obtainium) автоматично оновлюватиме Live Translate поверх встановленої версії **без втрати ключа Gemini та дозволу `DUMP`**:

- **В один дотик:** натисніть кнопку **Get it on Obtainium** вище й підтвердьте додавання в Obtainium.
- **Вручну:** відкрийте **Obtainium** → **Додати застосунок**, вставте посилання нижче та натисніть **Додати** → **Встановити**:
   ```text
   https://github.com/imadraude/live-translate-android
   ```

> **Порада:** якщо у вас уже є Shizuku, увімкніть **Використовувати Shizuku** у налаштуваннях Obtainium для оновлень в один дотик.

Також можна завантажити `LiveTranslate.apk` вручну зі сторінки [останнього релізу](https://github.com/imadraude/live-translate-android/releases/latest).

## Перший запуск

1. **Додайте ключ Gemini:** натисніть **+ Ключ** і вставте особистий ключ із [Google AI Studio](https://aistudio.google.com/apikey).
2. **Один раз надайте дозвіл `DUMP`** (потрібен локально, щоб знаходити активний плеєр і приглушувати оригінал):
   - Через **Shizuku / Termux** (команду можна скопіювати однією кнопкою прямо в застосунку):
     ```sh
     rish -c 'pm grant ua.livetranslate.app android.permission.DUMP'
     ```
   - Або через **ADB** з комп’ютера:
     ```sh
     adb shell pm grant ua.livetranslate.app android.permission.DUMP
     ```
   - Щоб відкликати дозвіл у будь-який момент:
     ```sh
     rish -c 'pm revoke ua.livetranslate.app android.permission.DUMP'
     ```
3. **Дозвольте показ поверх відео:** натисніть **Дозволити показ поверх відео**, щоб бачити субтитри й плаваючу кнопку поверх плеєра.
4. **Почніть переклад:** поставте зайві фонові плеєри на паузу, натисніть **Почати переклад**, підтвердіть системний діалог і запустіть відео.

## Як працюють автопошук плеєра й приглушення

Системний діалог захоплення Android не передає застосунку, який саме плеєр ви обрали. Live Translate локально читає таблицю `dumpsys media.audio_flinger` за подіями `AudioPlaybackCallback`, знаходить єдиний активний медіазастосунок у поточному профілі й підключає `DynamicsProcessing` до його аудіосесій.

- Якщо грають кілька плеєрів одночасно, перекладач чекає, доки залишиться один.
- Назва знайденого плеєра з’являється в інтерфейсі й сповіщенні ще до відправлення звуку в Gemini.
- Для зміни плеєра зупиніть сеанс і запустіть його знову.
- Деякі захищені плеєри або аудіовиходи можуть забороняти `AudioPlaybackCapture` чи `DynamicsProcessing` (детальніше в [документації Android](https://developer.android.com/media/platform/av-capture)).

## Приватність і безпека

Детально описано у [PRIVACY.md](PRIVACY.md). Коротко:

- Звук іде напряму з вашого телефона до Google Gemini API за вашим особистим ключем.
- Аудіо та історія субтитрів не зберігаються на диск.
- Ключ шифрується AES-256-GCM через Android Keystore; хмарний бекап і перенесення даних між пристроями вимкнено.
- Вивід `dumpsys` аналізується лише в оперативній пам’яті й нікуди не передається.

## Збірка та автопублікація релізів

Потрібні **JDK 21**, **Android SDK 36**, **Build-Tools 36.0.0**.

```sh
./gradlew testDebugUnitTest lintDebug assembleDebug assembleRelease
```

Пуш тегу `v*` (наприклад, `v1.3`) запускає GitHub Actions (`.github/workflows/android-apk.yml`), який проганяє тести, `lintDebug`, збирає R8-оптимізований реліз (~2.4 МБ), підписує `LiveTranslate.apk` через секрети `SIGNING_KEYSTORE_BASE64` / `SIGNING_KEYSTORE_PASSWORD` і публікує GitHub Release для Obtainium.

Для локального підпису залишається скрипт `sh sign-release.sh` (ключ `~/.android/live-translate/signing.p12` і пароль `~/.android/live-translate/pass`).

## Ліцензія

[MIT](LICENSE)
