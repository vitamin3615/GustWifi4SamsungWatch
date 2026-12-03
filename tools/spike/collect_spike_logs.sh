#!/usr/bin/env bash
set -euo pipefail

SERIAL="${1:-}"
ADB_BIN="${ADB_BIN:-adb}"
if [ -n "$SERIAL" ]; then
  ADB=("$ADB_BIN" -s "$SERIAL")
else
  ADB=("$ADB_BIN")
fi

OUT_DIR="spike-logs/$(date +%Y%m%d_%H%M%S)"
mkdir -p "$OUT_DIR"

echo "Collecting PortalRelay Phase 0 diagnostics into $OUT_DIR ..."

"${ADB[@]}" shell getprop ro.product.model > "$OUT_DIR/device_info.txt"
"${ADB[@]}" shell getprop ro.build.version.release >> "$OUT_DIR/device_info.txt"
"${ADB[@]}" shell getprop ro.build.version.sdk >> "$OUT_DIR/device_info.txt"
"${ADB[@]}" shell settings get global captive_portal_mode >> "$OUT_DIR/device_info.txt" || true

"${ADB[@]}" shell dumpsys connectivity > "$OUT_DIR/dumpsys_connectivity.txt"
"${ADB[@]}" shell dumpsys wifi > "$OUT_DIR/dumpsys_wifi.txt"
"${ADB[@]}" shell dumpsys network_stack > "$OUT_DIR/dumpsys_network_stack.txt" || true

"${ADB[@]}" logcat -d -b all \
  | grep -Ei "PortalRelaySpike|NetworkMonitor|ConnectivityService|WifiClientModeImpl|WearWifi|Sem.*Wifi|CaptivePortal" \
  > "$OUT_DIR/logcat_filtered.txt" || true

echo "Done! Summary:"
ls -lh "$OUT_DIR"
