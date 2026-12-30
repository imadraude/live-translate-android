# Розробка на хмарному ПК (Cloud Setup)

Репозиторій повністю готовий до перенесення на будь-яку хмарну Linux-машину, GitHub Codespaces, VS Code Dev Container або десктоп.

## Варіант 1: GitHub Codespaces / VS Code Dev Container (найшвидший)

У проєкті налаштовано `.devcontainer/devcontainer.json` (Java 21 + GitHub CLI + автоматичне встановлення Android SDK 36 і Build Tools 36.0.0).

1. Відкрийте приватний репозиторій `imadraude/live-translate-android` у Codespaces або локально в VS Code → **Reopen in Container**.
2. `postCreateCommand` автоматично запустить `scripts/bootstrap-cloud.sh --skip-build`, встановить SDK 36 і створить `local.properties`.
3. Перевірте збірку:

```sh
./gradlew testDebugUnitTest assembleDebug
```

## Варіант 2: Чиста Linux VM у хмарі (Ubuntu / Debian)

### 1. Базові пакети й клонування

```sh
sudo apt-get update
sudo apt-get install -y git openjdk-21-jdk curl unzip

# Авторизація GitHub CLI (або через SSH-ключ)
gh auth login
gh repo clone imadraude/live-translate-android
cd live-translate-android
```

### 2. Автоматичне налаштування Android SDK 36 і тестова збірка

```sh
./scripts/bootstrap-cloud.sh
```

Скрипт ідемпотентний: перевірить Java 17/21, завантажить Android `cmdline-tools`, прийме ліцензії, встановить `platform-tools`, `platforms;android-36`, `build-tools;36.0.0`, створить `local.properties` і прожене `./gradlew testDebugUnitTest assembleDebug`.

Щоб пропустити початкову збірку або вказати власну теку SDK:

```sh
./scripts/bootstrap-cloud.sh --skip-build --sdk-dir /opt/android-sdk
```

## Щоденна розробка

```sh
# Юніт-тести (JVM, виконуються за кілька секунд)
./gradlew testDebugUnitTest

# Debug APK для швидкого тестування
./gradlew assembleDebug
# -> app/build/outputs/apk/debug/app-debug.apk

# Release APK (непідписаний)
./gradlew assembleRelease
# -> app/build/outputs/apk/release/app-release-unsigned.apk
```

## Автоматичний підпис і випуск релізів через GitHub Actions

Ключ підпису (`signing.p12`, відбиток сертифіката SHA-256 `7931e89e060baf03ee31ea39765dadf4778a4063b3786f5f7f467d1467960316`) **вже завантажено в GitHub Actions Secrets** (`SIGNING_KEYSTORE_BASE64`, `SIGNING_KEYSTORE_PASSWORD`), тому на хмарному ПК не обов’язково тримати локальний keystore.

- **Кожен push у `main`:** CI проганяє юніт-тести, збирає `app-debug.apk` та **підписаний** `LiveTranslate.apk` і додає обидва як артефакти Workflow Run (доступні 7 / 14 днів).
- **Випуск нового релізу (наприклад, `v1.3`):**
  1. У `app/build.gradle.kts` оновіть `versionCode` (наприклад, `4`) і `versionName` (`"1.3"`).
  2. Закомітьте зміни в `main`.
  3. Створіть і запуште тег:
     ```sh
     git tag v1.3
     git push origin main --tags
     ```
  4. Workflow `.github/workflows/android-apk.yml` перевірить, що тег `v1.3` збігається з `versionName`, прожене тести, підпише `LiveTranslate.apk`, звірить SHA-256 сертифіката та автоматично опублікує GitHub Release `v1.3`.

## Встановлення оновленого APK на телефон

### Прямо з телефону в Termux (через Shizuku `~/rish`)

```sh
cd ~/live-translate-android
git pull
./scripts/install-on-phone.sh --release
```

Скрипт завантажить `LiveTranslate.apk` з останнього GitHub Release, встановить його через `pm install -r` (із коректним пайпом через `/data/local/tmp/`) і перевірить/видасть дозвіл `android.permission.DUMP`.

### З комп’ютера через ADB

```sh
./scripts/install-on-phone.sh --release
# або локально зібраний APK:
./scripts/install-on-phone.sh apk/LiveTranslate.apk
```

## Якщо потрібен локальний підпис на хмарному ПК (опційно)

За потреби скопіюйте `~/.android/live-translate/signing.p12` і `~/.android/live-translate/pass` з телефону зашифрованим каналом (наприклад, `scp` через Tailscale або захищений архів), виставте права `chmod 600` і запускайте:

```sh
./gradlew assembleRelease
./sign-release.sh
```

Ніколи не додавайте `signing.p12` і `pass` у git.

## Примітка для Termux

`gradle.properties` у репозиторії налаштовано під десктоп/хмару (`-Xmx2048m`, паралельна збірка, кешування). Якщо колись знадобиться збирати локально в Termux, додайте обмеження ресурсів у глобальний `~/.gradle/gradle.properties` (він має пріоритет над файлом проєкту):

```properties
android.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2
org.gradle.jvmargs=-Xmx1300m -XX:ActiveProcessorCount=3 -XX:+UseSerialGC -Dfile.encoding=UTF-8
org.gradle.workers.max=1
kotlin.compiler.execution.strategy=in-process
```
