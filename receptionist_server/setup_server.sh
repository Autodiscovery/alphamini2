#!/usr/bin/env bash
set -euo pipefail

DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
UV="${UV_BIN:-/home/robot/.local/bin/uv}"
if [[ ! -x "$UV" ]]; then
  UV="$(command -v uv)"
fi

"$UV" venv "$DIR/.venv" --python python3
"$UV" pip install --python "$DIR/.venv/bin/python" -r "$DIR/requirements.txt"

SPEECH_DIR="$DIR/speech_bin"
if [[ ! -x "$SPEECH_DIR/speech" ]]; then
  mkdir -p "$SPEECH_DIR"
  curl -fL "https://github.com/nyosegawa/speech.cpp/releases/download/v0.12.0/speech-0.12.0-linux-x64-vulkan.zip" -o /tmp/speech-vulkan.zip
  unzip -qo /tmp/speech-vulkan.zip -d "$SPEECH_DIR"
  rm -f /tmp/speech-vulkan.zip
  chmod +x "$SPEECH_DIR/speech"
fi

"$SPEECH_DIR/speech" pull haru-4b:q8_0
echo "Receptionist server + Haru-4B ready."
