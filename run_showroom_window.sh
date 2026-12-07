#!/usr/bin/env bash
set -euo pipefail

CMD="${1:-start}"
SERIAL="${2:-${ADB_SERIAL:-}}"
ARG3="${3:-}"
ARG4="${4:-}"

ADB="${ADB_BIN:-/home/robot/Android/Sdk/platform-tools/adb}"
if [[ ! -x "$ADB" ]]; then
  ADB="$(command -v adb)"
fi

if [[ -z "$SERIAL" ]]; then
  SERIAL="$("$ADB" devices | awk '$2 == "device" {print $1; exit}')"
fi

if [[ -z "$SERIAL" ]]; then
  echo "ERROR: No online Android device connected over ADB." >&2
  "$ADB" devices -l >&2 || true
  exit 1
fi

PKG="com.ubtrobot.mini.sdkdemo"
ACTIVITY="$PKG/.ShowroomWindowActivity"

echo "Using ADB target: $SERIAL"
"$ADB" -s "$SERIAL" shell pm grant "$PKG" android.permission.CAMERA >/dev/null 2>&1 || true
"$ADB" -s "$SERIAL" shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true

case "$CMD" in
  stop)
    "$ADB" -s "$SERIAL" logcat -c
    "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY" --es mode stop >/dev/null
    while IFS= read -r line; do
      echo "$line"
      if [[ "$line" == *"=== SHOWROOM WINDOW STOPPED ==="* ]]; then
        break
      fi
    done < <(timeout 25 "$ADB" -s "$SERIAL" logcat -v time -s ShowroomWindow:I)
    ;;
  wave)
    "$ADB" -s "$SERIAL" logcat -c
    "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY" --es mode wave >/dev/null
    while IFS= read -r line; do
      echo "$line"
      if [[ "$line" == *"=== SHOWROOM WAVE TEST COMPLETE ==="* ]]; then
        break
      fi
    done < <(timeout 20 "$ADB" -s "$SERIAL" logcat -v time -s ShowroomWindow:I)
    ;;
  upper_wave)
    ARM="${ARG3:-right}"
    "$ADB" -s "$SERIAL" logcat -c
    "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY" --es mode upper_wave --es arm "$ARM" >/dev/null
    while IFS= read -r line; do
      echo "$line"
      if [[ "$line" == *"=== SHOWROOM UPPER WAVE TEST COMPLETE ==="* ]]; then
        break
      fi
    done < <(timeout 35 "$ADB" -s "$SERIAL" logcat -v time -s ShowroomWindow:I)
    ;;
  idle_test)
    "$ADB" -s "$SERIAL" logcat -c
    "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY" --es mode idle_test >/dev/null
    while IFS= read -r line; do
      echo "$line"
      if [[ "$line" == *"=== SHOWROOM IDLE TEST COMPLETE ==="* ]]; then
        break
      fi
    done < <(timeout 35 "$ADB" -s "$SERIAL" logcat -v time -s ShowroomWindow:I)
    ;;
  logs)
    "$ADB" -s "$SERIAL" logcat -v time -s ShowroomWindow:I
    ;;
  start|*)
    ENGINE="${ARG3:-auto}"
    WAVE_STYLE="${ARG4:-auto}"
    "$ADB" -s "$SERIAL" logcat -c
    "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY" --es mode start --es engine "$ENGINE" --es wave_style "$WAVE_STYLE" >/dev/null
    echo "Showroom Window Greeter started (engine=$ENGINE wave_style=$WAVE_STYLE; Ctrl+C stops log viewing, run '$0 stop $SERIAL' to park)."
    "$ADB" -s "$SERIAL" logcat -v time -s ShowroomWindow:I
    ;;
esac
