#!/bin/zsh
# Run from Terminal.app on the Mac (needs macOS Bluetooth permission).
cd "${0:A:h}"
mkdir -p logs
LOG="logs/route-$(date +%Y%m%d-%H%M%S).log"
PY=../.venv/bin/python
ADB=~/Library/Android/sdk/platform-tools/adb
{
  echo "== stopping vendor app on phone"
  $ADB shell am force-stop com.qiwu.worldwide.ride 2>&1
  echo "== routes before"
  $PY igp.py -v routes
  echo "== upload test route (GPX converted to CNX)"
  $PY igp.py -v route-upload "routes/IGP Test.gpx" --title "IGP Test CNX"
  echo "== done"
} 2>&1 | tee "$LOG"
echo "Log: $PWD/$LOG"
