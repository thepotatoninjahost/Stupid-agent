#!/usr/bin/env bash
# Start the local HTTPS OpenAI-compatible fake provider on port 8443.
# Mode file: /tmp/fake_openai_mode.json (see fake_openai.py for modes).
set -euo pipefail
cd "$(dirname "$0")/../.."
if [ -f /tmp/fake_openai.pid ]; then kill "$(cat /tmp/fake_openai.pid)" 2>/dev/null || true; sleep 0.4; fi
[ -f /tmp/fake_openai_mode.json ] || echo '{"mode":"normal"}' > /tmp/fake_openai_mode.json
nohup python3 tools/emulator/fake_openai.py > /tmp/fake_openai.out 2>&1 &
echo $! > /tmp/fake_openai.pid
sleep 0.5
curl -sk https://127.0.0.1:8443/v1/models >/dev/null && echo "fake provider up on 8443"
