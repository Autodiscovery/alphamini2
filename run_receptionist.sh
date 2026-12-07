#!/usr/bin/env bash
set -euo pipefail

CMD="${1:-start}"
ARG2="${2:-}"
ARG3="${3:-}"

ADB="${ADB_BIN:-/home/robot/Android/Sdk/platform-tools/adb}"
if [[ ! -x "$ADB" ]]; then
  ADB="$(command -v adb)"
fi

SERVER_URL="${RECEPTIONIST_SERVER_URL:-http://192.168.8.197:8765}"

resolve_serial() {
  local s="${1:-${ADB_SERIAL:-}}"
  if [[ -z "$s" ]]; then
    s="$("$ADB" devices | awk '$2 == "device" {print $1; exit}')"
  fi
  echo "$s"
}

PKG="com.ubtrobot.mini.sdkdemo"
ACTIVITY="$PKG/.ReceptionistActivity"

case "$CMD" in
  guard_on|guard_off|guard_auto)
    GM="${CMD#guard_}"
    curl -fsS -X POST "$SERVER_URL/mode" \
      -H "Content-Type: application/json" \
      -d "{\"guard_mode\":\"$GM\"}"
    echo ""
    ;;
  schedule)
    START_T="${ARG2:-20:00}"
    END_T="${ARG3:-07:00}"
    curl -fsS -X POST "$SERVER_URL/mode" \
      -H "Content-Type: application/json" \
      -d "{\"guard_mode\":\"auto\",\"guard_start_time\":\"$START_T\",\"guard_end_time\":\"$END_T\"}"
    echo ""
    ;;
  status)
    curl -fsS "$SERVER_URL/mode"
    echo ""
    ;;
  ask)
    QUESTION="${ARG2:-What does Autodiscovery do?}"
    SERIAL="$(resolve_serial "$ARG3")"
    [[ -n "$SERIAL" ]] || { echo "ERROR: No ADB device connected." >&2; exit 1; }
    "$ADB" -s "$SERIAL" logcat -c
    ESCAPED_Q="${QUESTION//\'/\'\\\'\'}"
    "$ADB" -s "$SERIAL" shell "am start -W -n '$ACTIVITY' --es mode ask --es server_url '$SERVER_URL' --es question '$ESCAPED_Q'" >/dev/null
    while IFS= read -r line; do
      echo "$line"
      [[ "$line" == *"=== RECEPTIONIST ASK COMPLETE ==="* ]] && break
    done < <(timeout 75 "$ADB" -s "$SERIAL" logcat -v time -s ReceptionistApp:I)
    ;;
  test_alert)
    SERIAL="$(resolve_serial "$ARG2")"
    REC_SEC="${ARG3:-5}"
    [[ -n "$SERIAL" ]] || { echo "ERROR: No ADB device connected." >&2; exit 1; }
    "$ADB" -s "$SERIAL" shell pm grant "$PKG" android.permission.CAMERA >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" logcat -c
    "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY" --es mode test_alert --es server_url "$SERVER_URL" --ei record_sec "$REC_SEC" >/dev/null
    while IFS= read -r line; do
      echo "$line"
      [[ "$line" == *"=== NIGHT GUARD TEST ALERT COMPLETE ==="* ]] && break
    done < <(timeout 75 "$ADB" -s "$SERIAL" logcat -v time -s ReceptionistApp:I)
    ;;
  idle_test)
    SERIAL="$(resolve_serial "$ARG2")"
    [[ -n "$SERIAL" ]] || { echo "ERROR: No ADB device connected." >&2; exit 1; }
    "$ADB" -s "$SERIAL" logcat -c
    "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY" --es mode idle_test --es server_url "$SERVER_URL" >/dev/null
    while IFS= read -r line; do
      echo "$line"
      [[ "$line" == *"=== RECEPTIONIST IDLE TEST COMPLETE ==="* ]] && break
    done < <(timeout 35 "$ADB" -s "$SERIAL" logcat -v time -s ReceptionistApp:I)
    ;;
  stop)
    SERIAL="$(resolve_serial "$ARG2")"
    [[ -n "$SERIAL" ]] || { echo "ERROR: No ADB device connected." >&2; exit 1; }
    "$ADB" -s "$SERIAL" logcat -c
    "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY" --es mode stop --es server_url "$SERVER_URL" >/dev/null
    while IFS= read -r line; do
      echo "$line"
      [[ "$line" == *"=== RECEPTIONIST STOPPED ==="* ]] && break
    done < <(timeout 25 "$ADB" -s "$SERIAL" logcat -v time -s ReceptionistApp:I)
    ;;
  logs)
    SERIAL="$(resolve_serial "$ARG2")"
    [[ -n "$SERIAL" ]] || { echo "ERROR: No ADB device connected." >&2; exit 1; }
    "$ADB" -s "$SERIAL" logcat -v time -s ReceptionistApp:I
    ;;
  start|*)
    SERIAL="$(resolve_serial "$ARG2")"
    [[ -n "$SERIAL" ]] || { echo "ERROR: No ADB device connected." >&2; exit 1; }
    "$ADB" -s "$SERIAL" shell pm grant "$PKG" android.permission.CAMERA >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" shell pm grant "$PKG" android.permission.RECORD_AUDIO >/dev/null 2>&1 || true
    "$ADB" -s "$SERIAL" logcat -c
    "$ADB" -s "$SERIAL" shell am start -W -n "$ACTIVITY" --es mode start --es server_url "$SERVER_URL" >/dev/null
    echo "Receptionist & Night Guard started (server=$SERVER_URL; Ctrl+C stops log viewing, run '$0 stop $SERIAL' to park)."
    "$ADB" -s "$SERIAL" logcat -v time -s ReceptionistApp:I
    ;;
esac
