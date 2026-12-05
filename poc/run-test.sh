#!/bin/zsh
# Run from Terminal.app on the Mac (needs macOS Bluetooth permission).
# Output is mirrored to poc/logs/ so it can be inspected afterwards.
cd "${0:A:h}"
mkdir -p logs
LOG="logs/test-$(date +%Y%m%d-%H%M%S).log"
PY=../.venv/bin/python
ADB=~/Library/Android/sdk/platform-tools/adb
{
  echo "== stopping vendor app on phone (frees the BLE connection)"
  $ADB shell am force-stop com.qiwu.worldwide.ride 2>&1
  echo "== scan"
  $PY igp.py scan
  echo "== list"
  $PY igp.py -v list
  echo "== download latest activity"
  $PY igp.py -v download --latest 1 --out downloads
  echo "== done"
} 2>&1 | tee "$LOG"
echo "Log: $PWD/$LOG"
