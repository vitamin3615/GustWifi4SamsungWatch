# PortalRelay

**Legitimate captive-portal guest Wi-Fi sign-in for Wear OS smartwatches (including Samsung Galaxy Watch series)** — enabling **standalone watch Wi-Fi** on hotel, gym, hospital, workplace, and campus guest networks without root or MAC spoofing.

---

## Why This Exists

Wear OS omits `android.webkit.WebView` and lacks a working built-in `CaptivePortalLogin` UI. When you try to join a guest Wi-Fi network on a Samsung Galaxy Watch:

1. Android's `NetworkMonitor` probes `generate_204`, sees a captive portal, and flags the network unvalidated.
2. On Samsung Galaxy Watch (One UI Watch), `StWifiCaptivePortalAlertActivity` displays *"Not supported"* and forcibly disconnects the Wi-Fi network.
3. Even if you install a watch browser (e.g., Samsung Internet), traffic routes through your phone over Bluetooth (`COMPANION_PROXY`) while paired, and signing in on your phone authorizes your **phone's** MAC/IP — **not** your watch.

## How PortalRelay Works

```text
[Phone Chromium WebView]
   │  ProxyController: socks5://127.0.0.1:<port> (fail-closed, WebRTC stubbed)
   ▼
[Phone Loopback SOCKS5 Server + 4-Channel Pre-Warmed Pool]
   │  Wearable Data Layer (ChannelClient over Bluetooth)
   ▼
[Watch Foreground Service (connectedDevice)]
   │  Holds ConnectivityManager.requestNetwork(TRANSPORT_WIFI)
   │  (On Galaxy Watch: transactional Plan B window suppresses One UI disconnect)
   │  wifiNetwork.getAllByName() + wifiNetwork.socketFactory.createSocket()
   ▼
[Guest Wi-Fi Captive Portal / WLC]  <-- sees Watch's real MAC & IP!
```

1. **1-Tap on Watch (App or Wear OS Quick Tile)**: Tap **Connect Guest Wi-Fi**. PortalRelay arms its Wi-Fi hold (and, on Galaxy Watch `advanced` builds, a crash-safe 3-minute `captive_portal_mode=0` shield) and opens Watch Wi-Fi Settings.
2. **Join Guest Wi-Fi**: Tap your guest SSID on the watch. PortalRelay probes `generate_204` directly over the watch's Wi-Fi interface and sends a notification to your phone.
3. **Read & Accept on Phone**: Tap the notification on your phone to render the real guest portal inside a fail-closed Chromium `WebView` (full JS/SPA support, password autofill, SMS/email OTP). Every DNS lookup and TCP socket exits through your **Watch's Wi-Fi interface** with your Watch's real MAC and IP.
4. **Auto-Validate & Auto-Restore**: The instant your watch's probe returns a real HTTP `204`, PortalRelay automatically restores `captive_portal_mode` back to its stock value, calls `reportNetworkConnectivity(wifiNetwork, true)` to promote `NET_CAPABILITY_VALIDATED`, and releases the foreground service. Your watch now works **standalone on guest Wi-Fi** even after you leave your phone behind.

---

## Verified Hardware Results

Tested end-to-end on real **Samsung Galaxy Watch 9 (`SM-L350`, Android 17 / SDK 37)** + **Samsung Galaxy S24 FE (`SM-S721U1`, Android 17 / SDK 37)** against a real enterprise captive-portal guest Wi-Fi. See [docs/spike-results.md](docs/spike-results.md) for empirical logs, 25-channel burst benchmarks, and Android 17 findings.

---

## Installation & Setup

### Which Watch APK Should I Use?
- **Samsung Galaxy Watch (One UI Watch) — Use `wear-advanced`**: One UI Watch's `StWifiCaptivePortalAlertActivity` drops captive-portal Wi-Fi even while `NetworkRequest` is held. The `advanced` build includes a crash-safe, reboot-safe transactional shield that sets `captive_portal_mode=0` **only** during the 3-minute sign-in window and restores stock settings immediately upon HTTP `204`.
- **Other Wear OS watches (e.g., Pixel Watch) — Try `wear-standard` first**: Uses 100% pure public APIs with zero ADB setup.

### One-Time Galaxy Watch Setup (`advanced` flavor)
1. Install matching `:phone` and `:wear` (`advanced`) APKs signed with the **same certificate** and identical `applicationId` (`io.github.portalrelay`).
2. Enable **Developer options → ADB debugging & Wireless debugging** on your Galaxy Watch (on a home Wi-Fi or phone hotspot), connect via `adb`, and run once:
   ```bash
   adb shell pm grant io.github.portalrelay android.permission.WRITE_SECURE_SETTINGS
   ```
   *(This grant persists permanently across watch reboots — you never need ADB again, and you can turn Wireless debugging back OFF afterward to save battery.)*

---

## Repository Structure

| Path | Purpose |
| :--- | :--- |
| `:protocol` | Pure JVM Kotlin (zero Android deps): fail-closed RFC 1928 `Socks5Server` (`IPv4`/`Domain`/`IPv6`, rejects `BIND`/`UDP ASSOCIATE`), `PooledChannelTunnelTransport`, `ChannelHeaderCodec`, `PortalProbeClassifier`, and JUnit + MockWebServer tests. |
| `:wear` | Wear OS app (`standard` + `advanced` flavors), 1-tap `MainActivity`, Wear OS Quick Tile (`PortalRelayTileService`), `PortalHoldService`, `WatchTunnelRouter`, and crash-safe `PlanBShieldProvider`. |
| `:phone` | Companion Android app: pooled `ChannelClientTunnelTransport`, fail-closed `ProxyController` `PortalWebViewActivity` (WebRTC stub, popup sheet, SHA-256 session-scoped SSL confirmation, media/ad filter + Lite toggle), and link diagnostics. |
| `tools/spike/` | Local Python captive-portal simulator (`local_captive_portal.py`) and ADB diagnostic log collector (`collect_spike_logs.sh`). |
| `docs/` | Empirical hardware validation results ([spike-results.md](docs/spike-results.md)) and Phase 0 test guide ([PHASE0_SPIKE_GUIDE.md](docs/PHASE0_SPIKE_GUIDE.md)). |

---

## Building from Source

Requires JDK 17+ (tested on JDK 21) and Android SDK 35.

```bash
# Run pure-JVM protocol unit & end-to-end MockWebServer tests
./gradlew :protocol:test

# Build debug APKs (all share your local debug keystore)
./gradlew :wear:assembleStandardDebug :wear:assembleAdvancedDebug :phone:assembleDebug

# Run Android Lint across all variants
./gradlew :wear:lintStandardDebug :wear:lintAdvancedDebug :phone:lintDebug
```

> **Wearable Data Layer Signing Rule**: `:wear` and `:phone` **must** share the exact same `applicationId` (`io.github.portalrelay`) and signing key. Never add `applicationIdSuffix` to a single module/flavor.

---

## Honest Limitations & Fallbacks

- **Google OAuth SSO (`disallowed_useragent`)**: Google blocks sign-in inside embedded Android WebViews. When a portal redirects to `accounts.google.com`, PortalRelay detects this and prompts you to select an alternate sign-in method (email/terms/voucher) or use your phone's **Wi-Fi Sharing** hotspot.
- **Persistent MAC Randomization**: Keep your watch's default per-SSID persistent randomized MAC; rotating MACs invalidates gateway sessions across Wi-Fi sleep/wake.
- **Session Expiration**: Many public/enterprise guest Wi-Fi controllers expire authorizations every 12–24 hours; simply tap the PortalRelay Watch Tile when re-authentication is required.

---

## License

Apache License 2.0 — see [LICENSE](LICENSE).

*Samsung, Galaxy Watch, Wear OS, and Android are trademarks of their respective owners. PortalRelay is an independent open-source project.*
