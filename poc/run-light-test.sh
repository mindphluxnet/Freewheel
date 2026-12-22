#!/bin/zsh
# Run from Terminal.app on the Mac (needs macOS Bluetooth permission).
# Switch the lights on first. Output is mirrored to poc/logs/.
cd "${0:A:h}"
mkdir -p logs
LOG="logs/light-$(date +%Y%m%d-%H%M%S).log"
PY=../.venv/bin/python
ADB=~/Library/Android/sdk/platform-tools/adb
{
  echo "== stopping vendor app on phone (frees the BLE connection)"
  $ADB shell am force-stop com.qiwu.worldwide.ride 2>&1
  echo "== scan"
  $PY -u light.py scan
  echo "== probe (reads everything, switches the mode once for 2 s and back)"
  $PY -u light.py -v probe --switch
  echo "== done"
} 2>&1 | tee "$LOG"
echo "Log: $PWD/$LOG"
