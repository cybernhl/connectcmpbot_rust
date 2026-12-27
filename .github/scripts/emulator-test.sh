#!/usr/bin/env bash
# Android emulator instrumented test（KVM job 內，emulator 已開機後執行）。
# SSH smoke server 在 runner host 127.0.0.1:2222，emulator 以 10.0.2.2 連。
set -uo pipefail
./gradlew :shared-communication:connectedAndroidDeviceTest :shared:connectedAndroidDeviceTest \
  --console=plain --stacktrace 2>&1 | tee emulator.log
rc=${PIPESTATUS[0]}
echo "::notice::emulator gradle rc=$rc"
grep -E "ANDROID-(CBSSH|RUSSH|KOTLIN-TERMINAL|RUSSH-CHANNEL|RUSSH-BATCH4|SFTP-RUSSH|SFTP-CBSSH)-OK|tests completed|FAILED" emulator.log | head -20 |
  while IFS= read -r line; do echo "::notice::$line"; done
if [ $rc -eq 0 ]; then
  if ! grep -rq "ANDROID-RUSSH-BATCH4-OK" emulator.log \
      shared-communication/build/outputs/androidTest-results \
      shared-communication/build/reports/androidTests 2>/dev/null; then
    echo "::error::Android batch4 instrumented smoke 未執行（缺 ANDROID-RUSSH-BATCH4-OK）"
    exit 1
  fi
  echo "::notice::Android batch4 marker verified"
  for marker in ANDROID-SFTP-RUSSH-OK ANDROID-SFTP-CBSSH-OK; do
    if ! grep -rq "$marker" emulator.log \
        shared-communication/build/outputs/androidTest-results \
        shared-communication/build/reports/androidTests 2>/dev/null; then
      echo "::error::Android SFTP instrumented smoke 未執行（缺 $marker）"
      exit 1
    fi
  done
  echo "::notice::Android SFTP markers verified"
  if ! grep -rq "ANDROID-KOTLIN-TERMINAL-OK" emulator.log \
      shared/build/outputs/androidTest-results \
      shared/build/reports/androidTests 2>/dev/null; then
    echo "::error::Android 純 Kotlin emulator instrumented 測試未執行（缺 ANDROID-KOTLIN-TERMINAL-OK）"
    exit 1
  fi
  echo "::notice::Android kotlin-terminal marker verified"
fi
exit $rc
