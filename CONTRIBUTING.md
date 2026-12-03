# Contributing to PortalRelay

Contributions, bug reports, and device compatibility reports (especially across different Wear OS watch models and captive-portal vendors) are welcome!

## Development Setup
1. Install JDK 17 or JDK 21 and Android SDK 35.
2. Run the pure-JVM protocol tests without needing any Android hardware:
   ```bash
   ./gradlew :protocol:test
   ```
3. To test against a local captive-portal simulator on your LAN:
   ```bash
   python3 tools/spike/local_captive_portal.py --port 8080
   ```
4. Before opening a pull request, ensure all checks pass cleanly:
   ```bash
   ./gradlew :protocol:test :wear:lintStandardDebug :wear:lintAdvancedDebug :phone:lintDebug \
     :wear:assembleStandardDebug :wear:assembleAdvancedDebug :phone:assembleDebug
   ```

## Guidelines
- Never commit personal Wi-Fi SSIDs, MAC addresses, device serials, or `spike-logs/` captures.
- Preserve identical `applicationId` across `:wear` and `:phone` (required by Wearable Data Layer).
- Keep `:protocol` free of Android dependencies so core SOCKS5 and pooling logic remains fast and 100% JVM unit-testable.
