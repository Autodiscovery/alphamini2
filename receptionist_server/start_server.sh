#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

if [[ -x "$DIR/start_haru.sh" ]] && ! curl -fsS --max-time 1 http://127.0.0.1:8766/health >/dev/null 2>&1; then
  nohup "$DIR/start_haru.sh" >"$DIR/haru.log" 2>&1 &
  for _ in $(seq 1 30); do
    if curl -fsS --max-time 1 http://127.0.0.1:8766/health >/dev/null 2>&1; then
      break
    fi
    sleep 1
  done
fi

exec "$DIR/.venv/bin/python" "$DIR/server.py"
