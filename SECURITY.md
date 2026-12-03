# Security Model & Reporting

## Design Invariants

PortalRelay is engineered to **legitimately complete captive-portal agreements** on behalf of a Wear OS watch without compromising device or network security:

1. **No Access-Control Bypass or MAC Spoofing**: All portal requests egress directly from the watch's real Wi-Fi interface (`wifiNetwork.socketFactory`) with the watch's own MAC address and DHCP IP.
2. **Fail-Closed Loopback SOCKS5 Proxy**:
   - Binds strictly to IPv4 `127.0.0.1` on an ephemeral port (`ServerSocket(0, 64, 127.0.0.1)`).
   - Configured via `androidx.webkit.ProxyController` with **no** `addDirect()`, **no** `bypassSimpleHostnames()`, and **no** RFC 1918 bypasses.
   - Explicitly rejects SOCKS5 `BIND` (`0x02`) and `UDP ASSOCIATE` (`0x03`) with `0x07` so Chromium disables QUIC/UDP and tunnels everything over TCP through the watch.
3. **WebRTC Leak Mitigation**: Stubs `window.RTCPeerConnection` and `window.webkitRTCPeerConnection` at document start via `WebViewCompat.addDocumentStartJavaScript`.
4. **Strict TLS Certificate Handling**: `onReceivedSslError` cancels by default. Users may optionally approve a self-signed splash page only after inspecting its host, issuer, and SHA-256 fingerprint, scoped strictly to `(host, sha256)` for that single session.
5. **Crash-Safe `WRITE_SECURE_SETTINGS` Scope (`advanced` flavor only)**:
   - Records the exact prior `Settings.Global.captive_portal_mode` value (including unset/`null`) synchronously before changing it to `0`.
   - Automatically restores the saved original value upon real HTTP `204` validation, service stop/destroy, inexact 3-minute `AlarmManager` timeout, `BOOT_COMPLETED`, or next app launch.
6. **Minimal Permissions**: Phone companion requires zero Location, Bluetooth, or VPN permissions.

## Reporting a Vulnerability

Please report security issues privately via GitHub Security Advisories rather than opening a public issue.
