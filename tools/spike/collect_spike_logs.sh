#!/usr/bin/env bash
set -euo pipefail
umask 077

SERIAL="${1:-}"
ADB_BIN="${ADB_BIN:-adb}"
if [ -n "$SERIAL" ]; then
  ADB=("$ADB_BIN" -s "$SERIAL")
else
  ADB=("$ADB_BIN")
fi

OUT_DIR="spike-logs/$(date +%Y%m%d_%H%M%S)"
mkdir -p "$OUT_DIR"

redact_file() {
  local f="$1"
  local tmp="${f}.redacted"
  sed -E \
    -e 's/([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}/<MAC_REDACTED>/g' \
    -e 's#(https?://[^[:space:]?#]+)\?[^[:space:]"'"'"'<>]+#\1?<QUERY_REDACTED>#g' \
    "$f" > "$tmp"
  mv "$tmp" "$f"
}

echo "Collecting PortalRelay Phase 0 diagnostics into $OUT_DIR (permissions 0700) ..."

"${ADB[@]}" shell getprop ro.product.model > "$OUT_DIR/device_info.txt"
"${ADB[@]}" shell getprop ro.build.version.release >> "$OUT_DIR/device_info.txt"
"${ADB[@]}" shell getprop ro.build.version.sdk >> "$OUT_DIR/device_info.txt"
"${ADB[@]}" shell settings get global captive_portal_mode >> "$OUT_DIR/device_info.txt" || true

"${ADB[@]}" shell dumpsys connectivity > "$OUT_DIR/dumpsys_connectivity.txt"
"${ADB[@]}" shell dumpsys wifi > "$OUT_DIR/dumpsys_wifi.txt"
"${ADB[@]}" shell dumpsys network_stack > "$OUT_DIR/dumpsys_network_stack.txt" || true

"${ADB[@]}" logcat -d -b all \
  | grep -Ei "PortalRelay|NetworkMonitor|ConnectivityService|WifiClientModeImpl|WearWifi|Sem.*Wifi|CaptivePortal" \
  > "$OUT_DIR/logcat_filtered.txt" || true

for f in "$OUT_DIR"/*.txt; do
  redact_file "$f"
done

echo "Done! Summary:"
ls -lh "$OUT_DIR"
echo "WARNING: MAC addresses and URL query strings were redacted, but dumpsys files may still contain"
echo "         SSIDs, local IP addresses, or account names. Review before sharing publicly."
