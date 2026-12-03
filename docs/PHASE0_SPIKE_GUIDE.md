# Phase 0 Hardware Validation Spike Guide (Samsung Galaxy Watch 9)

This 1-day spike empirically tests the **make-or-break firmware assumptions** on your Samsung Galaxy Watch 9 before investing in full v1.0 polish.

## What Phase 0 Proves (or Falsifies)

1. **Captive Wi-Fi Hold (Existential Test)**: Does One UI Watch keep an unvalidated captive-portal Wi-Fi association alive for 10 minutes while `PortalHoldService` holds `requestNetwork(TRANSPORT_WIFI)` and Bluetooth is connected — or does `SemWifiManager` / `WearWifiMediator` drop it?
2. **Validation Promotion**: After completing the portal agreement over the Watch's `wifiNetwork.socketFactory`, does `reportNetworkConnectivity(wifiNetwork, true)` flip the watch to `NET_CAPABILITY_VALIDATED` within `<10s`?
3. **Standalone MAC Stability**: After releasing the request and letting Wi-Fi park for 5 minutes (Bluetooth on), does the Watch wake up with the **exact same randomized MAC** so standalone Wi-Fi remains authorized?
4. **Bluetooth `ChannelClient` Latency & Throughput**: Does 1-channel-per-socket handle a 25-channel burst cleanly under Bluetooth + 2.4 GHz Wi-Fi coexistence, or do we need a 4-channel idle pool / yamux mux?
5. **Zero-Leak Verification**: With the Phone in **Airplane Mode + Bluetooth ON**, does the guest portal still load cleanly inside `PortalWebViewActivity`?

---

## Step 1: Install Matching Debug APKs on Watch & Phone

Build both APKs on the same machine (so debug signing keys match):
```bash
./gradlew :wear:assembleStandardDebug :phone:assembleDebug
```

Install on Phone (USB or Wireless ADB):
```bash
adb -s <PHONE_SERIAL> install -r phone/build/outputs/apk/debug/phone-debug.apk
```

Enable Wireless Debugging on your Galaxy Watch 9 (*Settings → About watch → Software information → tap Software version 7× → Developer options → ADB debugging + Wireless debugging*), then pair and install:
```bash
adb pair <WATCH_IP>:<PAIR_PORT>
adb connect <WATCH_IP>:<CONNECT_PORT>
adb -s <WATCH_IP>:<CONNECT_PORT> install -r wear/build/outputs/apk/standard/debug/wear-standard-debug.apk
```

---

## Step 2: Run the Captive Wi-Fi Hold Matrix (Test A & Test B)

Use either a **real guest Wi-Fi** (gym/workplace/hotel) OR a controlled local `openNDS` 2.4 GHz AP (recommended if you want live ADB logcat during the test).

### Test A — Variant A (Single `TRANSPORT_WIFI + INTERNET` Hold)
1. Keep **Bluetooth connected** between Watch and Phone.
2. Open **PortalRelay** on the Watch and tap **`1. Start Hold (Var A)`**.
3. Tap **`2. Open Wi-Fi Settings`** and join the guest Wi-Fi SSID on the Watch.
4. Return to PortalRelay and observe the live status for **10 minutes** (test both screen-on and ambient/screen-off):
   - Record whether `Lost=` stays `0`.
   - Record whether `Probe:` captures the portal `302 -> <url>` (or `200` HTML).
5. On the Phone, tap the **"Sign in to Guest Wi-Fi for Watch"** notification (or open **PortalRelay Companion → Open Watch Portal Sign-In**).
   - **Bonus Zero-Leak Check**: Put your Phone in **Airplane Mode**, turn **Bluetooth back ON**, then load the portal! If it loads, 100% of bytes are tunneling through the Watch's Wi-Fi.
6. Read and click **Agree** on the Phone screen.
7. Watch for **`204 Validated!`** and **`Valid=true`** on the Watch within `<10s`.
8. Tap **`Stop Hold`**, wait **5 minutes** for Wi-Fi to park, then **turn Bluetooth OFF on the Watch** and confirm the Watch reconnects standalone to the guest Wi-Fi and loads internet without re-prompting!

### Test B — Variant B (Dual Hold, only if Test A drops)
If Variant A shows `Lost > 0` or `SemWifi` drops the SSID, tap **`1b. Start Dual Hold (Var B)`** and repeat Step 2.

### Test C — Plan B (`advanced` flavor, only if BOTH Variant A & B drop)
If One UI Watch still disconnects captive Wi-Fi despite an active `NetworkRequest`:
```bash
./gradlew :wear:assembleAdvancedDebug
adb -s <WATCH_SERIAL> install -r wear/build/outputs/apk/advanced/debug/wear-advanced-debug.apk
adb -s <WATCH_SERIAL> shell pm grant io.github.portalrelay android.permission.WRITE_SECURE_SETTINGS
```
Then on the Watch:
1. Tap **`Plan B: Start 3m Window`** (sets `captive_portal_mode=0`, saves prior value, arms restore watchdogs).
2. Tap **`1. Start Hold (Var A)`** → **`2. Open Wi-Fi Settings`** → join guest Wi-Fi → complete sign-in on Phone.
3. Verify the Watch log prints **`PlanB: restored captive_portal_mode=1`** immediately after `204`/validation!

---

## Step 3: Run the Phone-to-Watch ChannelClient Benchmark

While the Watch is actively connected to 2.4 GHz Wi-Fi AND Bluetooth:
1. Open **PortalRelay Companion** on the Phone.
2. Tap **`Phase 0 Bench: 25-Channel Concurrent Burst`** — record `ok/fail`, `p50`, `p95`, `max`, and the printed Verdict.
3. Tap **`Phase 0 Bench: 1 MB Echo Throughput`** — record `one-way KiB/s` and `aggregate KiB/s`.

---

## Step 4: Capture Diagnostic Logs

Run the automated collector while connected to the Watch over ADB:
```bash
./tools/spike/collect_spike_logs.sh <WATCH_SERIAL>
```
Record your findings alongside our Galaxy Watch 9 baseline in [spike-results.md](spike-results.md).

---

## Phase 0 Go / Pivot Decision Table

| Check | Go (`standard` v1.0) | Pivot Action |
| :--- | :--- | :--- |
| 10-min captive hold w/ BT active | `Lost == 0` | Try Variant B -> Variant C (`WifiNetworkSuggestion`) -> `advanced` Plan B |
| Probe & revalidation | Captures `302`/`200`, `Valid=true` `<10s` after accept | Check `dumpsys network_stack` for Samsung custom probe URL |
| Standalone reconnect after 5m park | Same MAC in `dumpsys wifi`, internet works BT-off | Enable `WifiNetworkSuggestion(RANDOMIZATION_PERSISTENT)` |
| 25-channel burst benchmark | `fail=0`, `p50 ≤ 250ms`, `p95 ≤ 400ms` | `250–600ms`: add 4-ch idle pool; `fail>0` or `p95>600ms`: build yamux mux |
| Phone Airplane Mode + BT ON test | Portal loads cleanly | Audit `ProxyController` & `WebView` version |
