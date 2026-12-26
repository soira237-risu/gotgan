#!/usr/bin/env bash
# Waits until adb reaches the emulator. After boot, and again after run.sh restarts adbd as root,
# adb can show the device as offline, and it stays offline until reconnected: in ten-run
# measurements that failed 3 of 20 jobs (and 2 of 20 after the boot wait alone) before any test ran.
for _ in $(seq 60); do
  [[ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]] && exit 0
  adb reconnect offline >/dev/null 2>&1 || true
  sleep 3
done
echo "::error::adb could not reach the emulator within 3 minutes"
adb devices -l
exit 1
