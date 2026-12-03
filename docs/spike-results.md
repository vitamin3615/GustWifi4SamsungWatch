# Phase 0 Hardware Spike Results (Samsung Galaxy Watch 9)

- **Date**: 2026-12-03
- **Watch Model / Firmware**: Samsung Galaxy Watch 9 (`SM-L350`, `fresh9blue`), Android 17 (SDK 37), Build `CP2A.260330.023.L350XXU1AZJ3`
- **Phone Model / OS**: Samsung Galaxy S24 FE (`SM-S721U1`), Android 17 (SDK 37)
- **Test Network**: Enterprise Open Guest Wi-Fi with captive-portal terms/agreement page (HTTP 200 / redirect on `generate_204`)

---

## 1. Confirmed Platform Facts on Galaxy Watch 9 (SDK 37)

- **No System WebView or CaptivePortalLogin**: `pm list packages` confirmed neither `com.google.android.webview`, `com.android.chrome`, nor `CaptivePortalLogin` is present on the watch.
- **Default Browser Routing**: `dumpsys connectivity` confirmed Samsung Internet (`com.sec.android.app.sbrowser`) binds to `COMPANION_PROXY` (`TRANSPORT_BLUETOOTH`) when Bluetooth is connected.
- **Samsung Captive-Portal Kill Switch Identified**:
  `logcat` captured `com.google.android.apps.wearable.settings/com.samsung.android.clockwork.settings.connection.wifi.StWifiCaptivePortalAlertActivity`.
  When `NetworkMonitor` flags a Wi-Fi network as a captive portal, One UI Watch pops up *"Not supported"* and disconnects the network — **even while a third-party `connectedDevice` Foreground Service actively holds `ConnectivityManager.requestNetwork(TRANSPORT_WIFI)`**.
- **Probe URLs**: Confirmed `NetworkMonitor` uses standard AOSP URLs (`http://connectivitycheck.gstatic.com/generate_204`, `https://connectivitycheck.gstatic.com/generate_204`, fallbacks `www.google.com/gen_204` & `play.googleapis.com/generate_204`), and `Settings.Global.captive_portal_mode` is unset (`null`) by default on stock firmware.

---

## 2. Captive Wi-Fi Hold Matrix

| Variant | BT State | Watch Behavior | End-to-End Sign-In Result | Verdict |
| :--- | :--- | :--- | :--- | :--- |
| **Variant A** (`TRANSPORT_WIFI + INTERNET`) | Connected | Associated briefly, probe detected portal & notified phone, then `StWifiCaptivePortalAlertActivity` displayed *"Not supported"* and dropped Wi-Fi (`code=3`). | Failed (watch dropped Wi-Fi before login) | **No-Go standalone on One UI Watch** |
| **Variant B** (Dual Hold: `INTERNET` + `no-INTERNET`) | Connected | Same behavior: `StWifiCaptivePortalAlertActivity` still displayed *"Not supported"* and dropped Wi-Fi. | Failed | **No-Go standalone on One UI Watch** |
| **Plan B (`advanced` flavor)** — Transactional `WRITE_SECURE_SETTINGS` 3-min `captive_portal_mode=0` window | Connected | `StWifiCaptivePortalAlertActivity` suppressed; Watch stayed connected; Phone WebView loaded the real guest agreement page over SOCKS5 -> Bluetooth -> Watch Wi-Fi; real HTTP `204` confirmed after accepting terms; `captive_portal_mode` auto-restored to unset (`null`). | **SUCCESS** | **GO — Primary Architecture for Galaxy Watch 9** |

---

## 3. Wearable Data Layer (`ChannelClient`) Benchmark

- **25-Channel Concurrent Burst** (under active 2.4 GHz Wi-Fi `2437 MHz` + Bluetooth coexistence):
  - `ok = 25 / 25`, `fail = 0`, `wall = 1571 ms`, `p50 = 1519 ms`, `p95 = 1564 ms`, `max = 1568 ms` (~63 ms amortized per channel; GMS serializes concurrent opens cleanly without dropping).
- **Transport Decision**:
  - 1-channel-per-socket already works reliably end-to-end with zero drops for real guest portals.
  - Adding a small 4-channel pre-warmed idle pool (or yamux-style single-stream mux behind `TunnelTransport`) is a clean v1.0/v1.1 latency optimization for heavy multi-asset portals.

---

## 4. Real-World Bugs Caught & Fixed During Phase 0

1. **Android 17 IPv6 Loopback Default**: `InetAddress.getLoopbackAddress()` bound IPv6 `[::1]` on Android 17 (SDK 37) instead of IPv4 `127.0.0.1`. Fixed `Socks5Server` (and debug relay) to bind explicitly to `InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))`.
2. **`WearableListenerService` Unbind Cancellation**: Play Services unbinds `WearableListenerService` shortly after `onChannelOpened()` returns; cancelling a service-scoped `CoroutineScope` in `onDestroy()` killed active streams. Fixed by routing into a process-scoped `WatchTunnelRouter`.
3. **`ChannelClient` `OutputStream.close()` Behavior**: Closing `OutputStream` on GMS `ChannelClient` tears down the bidirectional channel instead of performing a TCP half-close (`ChannelIOException`). Fixed in the echo benchmark and accounted for in tunnel teardown.
4. **Synthetic `NET_CAPABILITY_VALIDATED` Under Plan B**: While `captive_portal_mode=0` is active, `NetworkMonitor` marks unauthenticated Wi-Fi as `VALIDATED` immediately. Fixed `PortalHoldService` to restore Plan B **only** when our own `generate_204` probe receives a genuine HTTP `204`, preserving originally-unset (`null`) `captive_portal_mode` cleanly.

---

## 5. Phase 1 (v1.0) Decisions Locked by Phase 0

1. **Ship the `advanced` Plan B flow as the primary GitHub Release build for Galaxy Watch** (with clear one-time setup docs for `adb shell pm grant io.github.portalrelay android.permission.WRITE_SECURE_SETTINGS`, plus optional companion setup helper).
2. **Make the v1.0 Watch UX 1-tap**: A single Wear OS Tile / button that automatically starts the 3-minute crash-safe Plan B window + `PortalHoldService` hold + launches Wi-Fi Settings (instead of separate manual spike buttons), then auto-restores `captive_portal_mode` and stops the foreground service upon HTTP `204` validation!
3. **Keep `standard` flavor** for non-Samsung Wear OS watches (e.g., Pixel Watch) that do not have `StWifiCaptivePortalAlertActivity`.
