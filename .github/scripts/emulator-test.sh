#!/usr/bin/env bash
# Android emulator instrumented test（KVM job 內，emulator 已開機後執行）。
# SSH smoke server 在 runner host 127.0.0.1:2222，emulator 以 10.0.2.2 連。
set -uo pipefail
./gradlew :shared-communication:connectedAndroidDeviceTest :shared:connectedAndroidDeviceTest \
  --console=plain --stacktrace 2>&1 | tee emulator.log
rc=${PIPESTATUS[0]}
echo "::notice::emulator gradle rc=$rc"
grep -E "ANDROID-(CBSSH|RUSSH|TERMLIB|RUSSH-CHANNEL)-OK|tests completed|FAILED" emulator.log | head -20 |
  while IFS= read -r line; do echo "::notice::$line"; done
exit $rc
