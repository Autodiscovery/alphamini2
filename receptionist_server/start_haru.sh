#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SPEECH="$DIR/speech_bin/speech"
PERSONA="$(cat "$DIR/haru_persona.txt")"

exec "$SPEECH" serve haru-4b:q8_0 \
  --host 127.0.0.1 \
  --port 8766 \
  --device auto \
  --add-voice "autodiscovery=$DIR/haru_voice_ref.wav" \
  --voice autodiscovery \
  --language en \
  --name "Ao" \
  --gender female \
  --backchannel low \
  --eop-bias 0.5 \
  --max-seconds 15 \
  --persona "$PERSONA"
