#!/usr/bin/env bash
# Builds the debug APK for arm64, installs it on the phone reached by adb and opens it, then follows its log.
# Usage: bun run android [adb-serial]   (with one device connected the serial is optional)
set -euo pipefail
cd "$(dirname "$0")/.."

export ANDROID_HOME="${ANDROID_HOME:-$HOME/Android/Sdk}"
export NDK_HOME="${NDK_HOME:-$ANDROID_HOME/ndk/28.2.13676358}"
# Gradle 9 runs on 17+; the system default (25) also works, 17 is what the build was tested with
export JAVA_HOME="${JAVA_HOME:-$HOME/.sdkman/candidates/java/17.0.13-tem}"

serial=()
[[ $# -gt 0 ]] && serial=(-s "$1")

bun run sync
bunx tauri android build --debug --apk --target aarch64
apk=src-tauri/gen/android/app/build/outputs/apk/universal/debug/app-universal-debug.apk
adb "${serial[@]}" install -r "$apk"
adb "${serial[@]}" shell am start -n com.gusdslara.cloudpad/dev.gusdslara.cloudpad.MainActivity
# Page console, the HID bridge and Rust output (Ctrl+C stops following, the app keeps running)
adb "${serial[@]}" logcat -c
adb "${serial[@]}" logcat -v time -s 'Tauri/Console:*' 'CloudPad/Hid:*' 'RustStdoutStderr:*' 'chromium:*'
