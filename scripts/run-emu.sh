#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$HOME/Projects/yandex_dostavka_mcp"
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_AVD_HOME="$HOME/.config/.android/avd"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$PATH"

AVD_NAME="yandex_eda_play_api35"

LATEST_APK=$(ls -1t "$PROJECT_DIR/dist"/yandex-eda-mcp-v*.apk 2>/dev/null | head -n1 || true)
if [ -z "$LATEST_APK" ]; then
  echo "APK не найден в $PROJECT_DIR/dist" >&2
  exit 1
fi

adb start-server >/dev/null 2>&1 || true

install_and_launch() {
  local serial="$1"
  adb -s "$serial" wait-for-device
  for _ in $(seq 1 90); do
    if [ "$(adb -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
      break
    fi
    sleep 2
  done
  echo "Устанавливаю $(basename "$LATEST_APK") на $serial..."
  adb -s "$serial" install -r "$LATEST_APK" || (adb -s "$serial" uninstall ru.playinspirits.yandexedamcp && adb -s "$serial" install "$LATEST_APK")
  adb -s "$serial" shell am start -n ru.playinspirits.yandexedamcp/.MainActivity
}

# Проверяем, не запущен ли уже нужный эмулятор
EXISTING_SERIAL=""
while read -r serial state _; do
  if [[ "$serial" == emulator-* && "$state" == "device" ]]; then
    running_avd=$(adb -s "$serial" emu avd name 2>/dev/null | head -n1 | tr -d '\r' || true)
    if [ "$running_avd" = "$AVD_NAME" ]; then
      EXISTING_SERIAL="$serial"
      break
    fi
  fi
done < <(adb devices | tail -n +2)

if [ -n "$EXISTING_SERIAL" ]; then
  echo "Эмулятор $AVD_NAME уже запущен ($EXISTING_SERIAL) — переиспользую без повторного запуска."
  install_and_launch "$EXISTING_SERIAL"
  exit 0
fi

# Запускаем установщик в фоне: дождётся загрузки нового эмулятора, поставит APK и откроет приложение
(
  adb wait-for-device
  SERIAL=$(adb devices | awk '/^emulator-.*[[:space:]]device$/ {print $1; exit}')
  if [ -n "$SERIAL" ]; then
    install_and_launch "$SERIAL"
  fi
) &

echo "Запускаю эмулятор $AVD_NAME..."
exec emulator -avd "$AVD_NAME" -no-snapshot-load -no-boot-anim -gpu swiftshader_indirect -dns-server 77.88.8.8,8.8.8.8 -no-audio -no-metrics
