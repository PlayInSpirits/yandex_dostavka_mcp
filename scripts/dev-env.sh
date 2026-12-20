#!/usr/bin/env bash
set -euo pipefail

export JAVA_HOME="$HOME/.local/share/jdk-17"
export ANDROID_HOME="$HOME/Android/Sdk"
export ANDROID_SDK_ROOT="$HOME/Android/Sdk"
export ANDROID_AVD_HOME="$HOME/.config/.android/avd"
export PATH="$JAVA_HOME/bin:$HOME/.local/share/gradle-8.10.2/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/emulator:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"

case "${1:-status}" in
  emulator-headless)
    exec emulator -avd yandex_eda_api35 -no-window -no-snapshot-load -no-boot-anim -gpu swiftshader_indirect -dns-server 77.88.8.8,8.8.8.8 -no-audio -no-metrics
    ;;
  emulator-ui)
    adb start-server >/dev/null 2>&1 || true
    exec emulator -avd yandex_eda_api35 -no-snapshot-load -no-boot-anim -gpu swiftshader_indirect -dns-server 77.88.8.8,8.8.8.8 -no-audio -no-metrics
    ;;
  devtools)
    PID=$(adb shell pidof ru.playinspirits.yandexedamcp | tr -d '\r')
    if [ -z "$PID" ]; then
      echo "App is not running on adb device" >&2
      exit 1
    fi
    adb forward tcp:9222 "localabstract:webview_devtools_remote_${PID}"
    echo "Chrome DevTools WebView forward: http://127.0.0.1:9222/json"
    curl -sS http://127.0.0.1:9222/json
    ;;
  test)
    gradle testDebugUnitTest testReleaseUnitTest connectedDebugAndroidTest --no-daemon
    ;;
  status)
    adb devices -l
    echo "JAVA_HOME=$JAVA_HOME"
    echo "ANDROID_HOME=$ANDROID_HOME"
    ;;
  *)
    echo "Usage: $0 {status|emulator-headless|emulator-ui|devtools|test}" >&2
    exit 1
    ;;
esac
