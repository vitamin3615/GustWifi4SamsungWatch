# PortalRelay

**Legitimate captive-portal guest Wi-Fi sign-in for Wear OS smartwatches (including Samsung Galaxy Watch series)** — enabling **standalone watch Wi-Fi** on hotel, gym, hospital, workplace, and campus guest networks without root or MAC spoofing.

---

## Download Ready-to-Install APKs

Pre-built, signed, R8-minified APKs are published on **[GitHub Releases (Latest)](https://github.com/vitamin3615/GustWifi4SamsungWatch/releases/latest)**:

| File | Device | When to Use |
| :--- | :--- | :--- |
| **`PortalRelay-phone-v*.apk`** | Android Phone | Required on your paired Android phone |
| **`PortalRelay-wear-galaxy-watch-v*.apk`** | Samsung Galaxy Watch | **Recommended for Galaxy Watch / One UI Watch** — includes crash-safe transactional captive-portal shield |
| **`PortalRelay-wear-standard-v*.apk`** | Other Wear OS Watches | Try this first on Pixel Watch or stock Wear OS (pure public APIs, zero ADB setup) |
| **`SHA256SUMS.txt`** | Checksums | Verify APK integrity before installing |

> **Important (Wearable Data Layer Signing Rule):** Always download and install the **Phone APK** and **Watch APK** from the **same release**. Wear OS requires both apps to share the exact same `applicationId` (`io.github.portalrelay`) and signing certificate.

### Quick Install Steps
1. **Install on Phone:** Download `PortalRelay-phone-v*.apk` on your Android phone and tap to install (enable *"Install unknown apps"* if prompted).
2. **Install on Watch:** Sideload the matching Watch APK onto your smartwatch via `adb install PortalRelay-wear-galaxy-watch-v*.apk` (or using a Wear OS sideload helper such as Wear Installer 2 / Bugjaeger).
3. **One-Time Samsung Galaxy Watch Setup (`galaxy-watch` / `advanced` APK only):**
   Enable **Developer options → ADB debugging & Wireless debugging** on your Galaxy Watch (while on home Wi-Fi or phone hotspot), connect via `adb`, and run **once**:
   ```bash
   adb shell pm grant io.github.portalrelay android.permission.WRITE_SECURE_SETTINGS
   ```
   *(This grant persists permanently across watch reboots — you can turn Wireless debugging back OFF afterward to save battery.)*

---

## Why This Exists

Wear OS omits `android.webkit.WebView` and lacks a working built-in `CaptivePortalLogin` UI. When you try to join a guest Wi-Fi network on a Samsung Galaxy Watch:

1. Android's `NetworkMonitor` probes `generate_204`, sees a captive portal, and flags the network unvalidated.
2. On Samsung Galaxy Watch (One UI Watch), `StWifiCaptivePortalAlertActivity` displays *"Not supported"* and forcibly disconnects the Wi-Fi network.
3. Even if you install a watch browser (e.g., Samsung Internet), traffic routes through your phone over Bluetooth (`COMPANION_PROXY`) while paired, and signing in on your phone authorizes your **phone's** MAC/IP — **not** your watch.

## How PortalRelay Works

```text
[Phone Chromium WebView (ephemeral cache/cookies, http/https only)]
   │  ProxyController: socks5://127.0.0.1:<port> (fail-closed, implicit bypasses removed, WebRTC stubbed)
   ▼
[Phone Loopback SOCKS5 Server + 4-Channel Pre-Warmed Pool (auto-closes after validation)]
   │  Wearable Data Layer (ChannelClient over Bluetooth)
   ▼
[Watch Foreground Service (connectedDevice) + DestinationPolicy SSRF Filter]
   │  Holds ConnectivityManager.requestNetwork(TRANSPORT_WIFI)
   │  (On Galaxy Watch: transactional Plan B window suppresses One UI disconnect)
   │  wifiNetwork.getAllByName() + wifiNetwork.socketFactory.createSocket()
   ▼
[Guest Wi-Fi Captive Portal / WLC]  <-- sees Watch's real MAC & IP!
```

1. **1-Tap on Watch (App or Wear OS Quick Tile)**: Tap **Connect Wi-Fi**. PortalRelay arms its Wi-Fi hold (and, on Galaxy Watch `advanced` builds, a crash-safe, Direct-Boot-safe `captive_portal_mode=0` window) and opens Watch Wi-Fi Settings.
2. **Join Guest Wi-Fi**: Tap your guest SSID on the watch. PortalRelay probes `generate_204` directly over the watch's Wi-Fi interface and sends a privacy-redacted notification to your phone.
3. **Read & Accept on Phone**: Tap the notification on your phone to render the real guest portal inside a fail-closed Chromium `WebView` (full JS/SPA support, password autofill, SMS/email OTP). Every DNS lookup and TCP socket exits through your **Watch's Wi-Fi interface** with your Watch's real MAC and IP.
4. **Auto-Validate & Auto-Restore**: The instant your watch's probe returns a real HTTP `204`, PortalRelay automatically restores `captive_portal_mode` back to its stock value, calls `reportNetworkConnectivity(wifiNetwork, true)` to promote `NET_CAPABILITY_VALIDATED`, closes active tunnels, and releases the foreground service. Your watch now works **standalone on guest Wi-Fi** even after you leave your phone behind.

---

## Verified Hardware Results

Tested end-to-end on real **Samsung Galaxy Watch 9 (`SM-L350`, Android 17 / SDK 37)** + **Samsung Galaxy S24 FE (`SM-S721U1`, Android 17 / SDK 37)** against a real enterprise captive-portal guest Wi-Fi. See [docs/spike-results.md](docs/spike-results.md) for empirical logs, 25-channel burst benchmarks, and Android 17 findings.

---

## Security & Privacy

See [SECURITY.md](SECURITY.md) for our complete security architecture, including:
- Strict `http`/`https`-only portal URL validation and lockscreen token redaction
- Watch-side `DestinationPolicy` SSRF egress filter blocking loopback, link-local, Watch interface IPs, and non-web daemon ports (e.g., ADB `5555`)
- Fail-closed `ProxyController` with `.removeImplicitRules()`, single-owner lifecycle guards, ephemeral per-session cookies/cache/storage, main-frame-only self-signed cert prompts, and WebRTC stubbing
- Direct-Boot-aware transactional `captive_portal_mode` restoration with a hard 10-minute session ceiling and authenticated Wear Tile auto-connect

---

## Repository Structure

| Path | Purpose |
| :--- | :--- |
| `:protocol` | Pure JVM Kotlin (zero Android deps): fail-closed RFC 1928 `Socks5Server` (`IPv4`/`Domain`/`IPv6`, rejects `BIND`/`UDP ASSOCIATE`, bounded concurrency & timeouts), `DestinationPolicy` SSRF filter, `PooledChannelTunnelTransport`, `ChannelHeaderCodec`, `PortalProbeClassifier`, and JUnit + MockWebServer tests. |
| `:wear` | Wear OS app (`standard` + `advanced` flavors), 1-tap `MainActivity`, authenticated Wear OS Quick Tile (`PortalRelayTileService`), `PortalHoldService`, bounded `WatchTunnelRouter`, and Direct-Boot-safe `PlanBShieldProvider`. |
| `:phone` | Companion Android app: pooled `ChannelClientTunnelTransport`, fail-closed `ProxyController` `PortalWebViewActivity` (ephemeral session data, WebRTC stub, single user-gesture popup with origin bar, main-frame SHA-256 SSL confirmation, media/ad filter + Lite toggle), and link diagnostics. |
| `tools/spike/` | Local Python captive-portal simulator (`local_captive_portal.py`) and privacy-redacted ADB diagnostic log collector (`collect_spike_logs.sh`). |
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
