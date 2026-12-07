#!/usr/bin/env bash
set -euo pipefail

MODE="${1:-all}"
ADB="${ADB_BIN:-/home/robot/Android/Sdk/platform-tools/adb}"
if [[ ! -x "$ADB" ]]; then
  ADB="$(command -v adb)"
fi

SERIAL="${2:-${ADB_SERIAL:-}}"
if [[ -z "$SERIAL" ]]; then
  SERIAL="$("$ADB" devices | awk '$2 == "device" {print $1; exit}')"
fi

if [[ -z "$SERIAL" ]]; then
  echo "ERROR: No online Android device connected over ADB." >&2
  "$ADB" devices -l >&2 || true
  exit 1
fi

PKG="com.ubtrobot.mini.sdkdemo"
ACTIVITY="$PKG/.VoiceMovementDemoActivity"

echo "Using ADB target: $SERIAL"
"$ADB" -s "$SERIAL" logcat -c
"$ADB" -s "$SERIAL" shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true

echo "Launching $ACTIVITY with mode=$MODE..."
"$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY" --es mode "$MODE" >/dev/null

echo "Streaming AlphaMiniDemo logs (waiting for completion)..."
while IFS= read -r line; do
  echo "$line"
  if [[ "$line" == *"=== DEMO COMPLETE ==="* || "$line" == *"=== DEMO STOPPED ==="* ]]; then
    break
  fi
done < <(timeout 60 "$ADB" -s "$SERIAL" logcat -v time -s AlphaMiniDemo:I)
exit 0
