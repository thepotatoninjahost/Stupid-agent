# Vorv emulator test rig

Files:
- `fake_openai.py`: local HTTPS OpenAI-compatible provider on `https://0.0.0.0:8443/v1`.
  Controlled by `/tmp/fake_openai_mode.json` (modes include `normal`, `slow`, `tail_pause`,
  `disconnect`, `http401/403/429/500/503`, `empty`, `nonjson`, `truncated`, `no_done`,
  `bad_tool_args`, `tool_loop`, `huge`, `cut2048`, `all_fail`, `one_fail_then_ok`; see the file).
- `run_fake.sh`: restarts the fake provider in one command.
- `vorv_emu.py`: small adb/uiautomator helper (`tap`, `type`, `shot`, `swipe`, etc.).
- `fake-openai.crt`, `vorv-ca.crt`: public certificates; private `*.key` files are ignored by git.

Host/emulator wiring used for the pass:
- Emulator API 34 x86_64 (`vorv34`), KVM, 2 GB RAM, headless.
- Inside the emulator, add `198.51.100.10 fake.vorv.test` to `/system/etc/hosts` and DNAT port 8443:
  `adb root && adb remount`
  `adb shell "echo '198.51.100.10 fake.vorv.test' >> /system/etc/hosts"`
  `adb shell "iptables -t nat -A OUTPUT -d 198.51.100.10/32 -p tcp --dport 8443 -j DNAT --to-destination 10.0.2.2:8443"`
- Trust the CA for the debug app (user CA store or debug network security config).
- Install `dist/Vorv-0.9.54-beta.apk` with `adb install -r` (or fresh uninstall/install).
- App custom provider: `https://fake.vorv.test:8443/v1`, model `fake-vorv-1`, any non-empty key.
