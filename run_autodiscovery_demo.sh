#!/usr/bin/env bash
set -euo pipefail

CMD="${1:-intro}"
ARG2="${2:-}"
ARG3="${3:-}"

ADB="${ADB_BIN:-/home/robot/Android/Sdk/platform-tools/adb}"
if [[ ! -x "$ADB" ]]; then
  ADB="$(command -v adb)"
fi

if [[ "$CMD" == "ask" ]]; then
  QUESTION="${ARG2:-What does Autodiscovery do?}"
  SERIAL="${ARG3:-${ADB_SERIAL:-}}"
else
  QUESTION=""
  SERIAL="${ARG2:-${ADB_SERIAL:-}}"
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
ACTIVITY="$PKG/.AutodiscoveryDemoActivity"

echo "Using ADB target: $SERIAL"
"$ADB" -s "$SERIAL" logcat -c
"$ADB" -s "$SERIAL" shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true

echo "Launching $ACTIVITY (mode=$CMD)..."
if [[ "$CMD" == "ask" ]]; then
  ESCAPED_Q="${QUESTION//\'/\'\\\'\'}"
  "$ADB" -s "$SERIAL" shell "am start -W -n '$ACTIVITY' --es mode ask --es question '$ESCAPED_Q'" >/dev/null
else
  "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY" --es mode "$CMD" >/dev/null
fi

echo "Streaming AutodiscoveryDemo logs (waiting for completion)..."
while IFS= read -r line; do
  echo "$line"
  if [[ "$line" == *"=== AUTODISCOVERY DEMO COMPLETE ==="* || "$line" == *"=== AUTODISCOVERY DEMO STOPPED ==="* ]]; then
    break
  fi
done < <(timeout 90 "$ADB" -s "$SERIAL" logcat -v time -s AutodiscoveryDemo:I)
exit 0
