#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="$HOME/Projects/yandex_dostavka_mcp"
export JAVA_HOME="$HOME/.local/share/jdk-17"
export ANDROID_HOME="$HOME/Android/Sdk"
export PATH="$JAVA_HOME/bin:$HOME/.local/share/gradle-8.10.2/bin:$ANDROID_HOME/platform-tools:$PATH"

VER_NAME=$(grep -oE 'versionName\s*=\s*"[^"]+"' "$PROJECT_DIR/app/build.gradle.kts" | head -n1 | cut -d'"' -f2)
APK_NAME="yandex-eda-mcp-v${VER_NAME}.apk"
APK_PATH="$PROJECT_DIR/dist/$APK_NAME"

build_apk() {
  cd "$PROJECT_DIR"
  source "$HOME/.config/yandex-eda-mcp/keystore/backup-info.txt"
  export ANDROID_KEYSTORE_PATH="$KEYSTORE"
  export ANDROID_KEYSTORE_PASSWORD="$STORE_PASS"
  export ANDROID_KEY_ALIAS="$ALIAS"
  export ANDROID_KEY_PASSWORD="$KEY_PASS"

  gradle testReleaseUnitTest assembleRelease --no-daemon
  mkdir -p "$PROJECT_DIR/dist"
  cp app/build/outputs/apk/release/app-release.apk "$APK_PATH"
  sha256sum "$APK_PATH" > "${APK_PATH}.sha256"
  echo "Готово: $APK_PATH"
  cat "${APK_PATH}.sha256"
}

install_adb() {
  [ -f "$APK_PATH" ] || build_apk
  adb devices -l
  adb install -r "$APK_PATH"
  adb shell am start -n ru.playinspirits.yandexedamcp/.MainActivity
}

serve_wifi() {
  [ -f "$APK_PATH" ] || build_apk
  PORT="${2:-8787}"
  IP=$(ip route get 1.1.1.1 2>/dev/null | awk '/src/ {for(i=1;i<=NF;i++) if($i=="src") print $(i+1)}' | head -n1)
  IP="${IP:-127.0.0.1}"
  echo "Скачай APK на телефоне по Wi-Fi:"
  echo "  http://${IP}:${PORT}/${APK_NAME}"
  echo "(Ctrl+C для остановки)"
  cd "$PROJECT_DIR/dist"
  exec python3 -m http.server "$PORT" --bind 0.0.0.0
}

case "${1:-serve}" in
  build) build_apk ;;
  adb) install_adb ;;
  serve) serve_wifi "$@" ;;
  *)
    echo "Использование: $0 {serve [port]|adb|build}" >&2
    exit 1
    ;;
esac
