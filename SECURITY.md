# Security Model & Reporting

## Design Invariants

PortalRelay is engineered to **legitimately complete captive-portal agreements** on behalf of a Wear OS watch without compromising device, companion phone, or network security:

1. **No Access-Control Bypass or MAC Spoofing**: All portal requests egress directly from the watch's real Wi-Fi interface (`wifiNetwork.socketFactory`) with the watch's own MAC address and DHCP IP.
2. **Strict Portal URL Validation & Privacy Redaction**:
   - All redirect `Location` headers, Wear Data Layer URLs, manual URLs, and WebView navigations are restricted strictly to `http://` and `https://` with non-empty hostnames and a 4,096-byte length ceiling. Disallowed schemes (`file://`, `content://`, `javascript:`, `intent://`, etc.) are rejected, and embedded URI `userinfo` is stripped.
   - Lockscreen notifications and logs display only `scheme://host[:port]` (marked `VISIBILITY_PRIVATE`), preventing session tokens, voucher codes, or MAC addresses in query strings from leaking.
3. **Watch-Side SSRF Egress Filtering (`DestinationPolicy`)**:
   - Every IPv4/IPv6 literal and every DNS result resolved on the Watch's Wi-Fi network is validated before `connect()`.
   - Blocks loopback (`127.0.0.0/8`, `::1`), IPv4-mapped IPv6 equivalents (`::ffff:127.0.0.1`), unspecified (`0.0.0.0/8`, `::`), link-local / cloud metadata (`169.254.0.0/16`, `fe80::/10`), multicast, limited broadcast (`255.255.255.255`), the Watch's own Wi-Fi interface addresses, and non-web daemon ports (FTP/SSH/Telnet/SMTP/SMB/MySQL/PostgreSQL/ADB `5555`/Redis).
   - Preserves full compatibility with RFC 1918, CGNAT, IPv6 ULA, and public captive-portal gateways on HTTP/HTTPS and custom portal ports.
4. **Fail-Closed Loopback SOCKS5 Proxy & Single-Owner `ProxyController`**:
   - Binds strictly to IPv4 `127.0.0.1` on an ephemeral port (`ServerSocket(0, 64, 127.0.0.1)`) with bounded concurrency (32 connections), handshake timeouts (15s), and idle socket timeouts (120s).
   - Configured via `androidx.webkit.ProxyController` with **no** `addDirect()`, **no** `bypassSimpleHostnames()`, and **`.removeImplicitRules()`** so Chromium cannot bypass the tunnel to hit Phone `localhost` or `169.254/16`.
   - `PortalWebViewActivity` uses `launchMode="singleTask"`, generation-scoped `ProxyController` ownership, and destroys all WebViews before closing the tunnel and clearing the proxy override.
   - The SOCKS5 listener automatically shuts down ~2 seconds after the Watch confirms HTTP `204` validation.
   - Explicitly rejects SOCKS5 `BIND` (`0x02`) and `UDP ASSOCIATE` (`0x03`) with `0x07` so Chromium disables QUIC/UDP.
5. **Hardened Ephemeral WebView**:
   - Disables `allowFileAccess`, `allowContentAccess`, `allowFileAccessFromFileURLs`, `allowUniversalAccessFromFileURLs`, and `javaScriptCanOpenWindowsAutomatically`.
   - Uses `LOAD_NO_CACHE` and clears WebView cache, cookies (`CookieManager.removeAllCookies`), `WebStorage`, and SSL preferences before loading a new portal and on teardown so credentials and HTTP cache entries never bleed across guest networks.
   - Stubs `RTCPeerConnection`, `webkitRTCPeerConnection`, `mozRTCPeerConnection`, `RTCDataChannel`, and `navigator.mediaDevices` via `DOCUMENT_START_SCRIPT` (with `onPageStarted` fallback).
   - Displays `[HTTPS]` / `[HTTP - Not Secure]` host indicator in both main WebView and popups; popups require a user gesture, are capped at 1 window, and include a visible origin bar and Close button.
6. **Main-Frame-Only Self-Signed Certificate Confirmation**:
   - `onReceivedSslError` cancels by default, fails closed if the certificate SHA-256 fingerprint is unavailable, blocks third-party subresource TLS bypasses, and limits prompts to one active dialog at a time.
   - Users may approve a self-signed splash page only for the active main-frame host after inspecting its host, error type, issuer, and SHA-256 fingerprint; approvals are cleared on teardown.
7. **Crash-Safe, Direct-Boot-Safe `WRITE_SECURE_SETTINGS` Scope (`advanced` flavor only)**:
   - Persists the exact prior `Settings.Global.captive_portal_mode` value (including unset/`null`) synchronously in Device-Protected Storage before switching it to `0`.
   - Automatically restores the saved value upon real HTTP `204` validation, service stop/destroy, Doze-resilient `AlarmManager.setAndAllowWhileIdle` timeout, `LOCKED_BOOT_COMPLETED` / `BOOT_COMPLETED`, app launch, or a hard 10-minute session ceiling.
   - Watch `MainActivity` requires a per-install cryptographic token (`TileLaunchAuth`) before honoring `EXTRA_AUTO_CONNECT` from the Wear OS Quick Tile, preventing third-party apps from triggering privileged settings changes via exported intents.
8. **Minimal Permissions & Scoped Cleartext**:
   - Phone companion requires zero Location, Bluetooth, or VPN permissions.
   - Watch app restricts cleartext HTTP via `network_security_config.xml` exclusively to captive-portal probe domains (`connectivitycheck.gstatic.com`, `neverssl.com`).
9. **Hardened CI/CD Supply Chain**:
   - All GitHub Actions are pinned to immutable commit SHAs with least-privilege permissions, two-job build/publish separation, and zero CLI-argument secret exposure.

## Known Residual Considerations

- **Ephemeral Loopback SOCKS5 Window on Phone**: Android's Chromium `ProxyController` does not support RFC 1929 SOCKS5 username/password authentication, and HTTP `407` proxy authentication inside Android WebView is unreliable across WebView versions. Consequently, while `PortalWebViewActivity` is actively open prior to HTTP `204` validation, another local app on the same Android phone could theoretically connect to the ephemeral `127.0.0.1:<port>` listener. This exposure is tightly bounded in practice: the listener opens only during an active user-initiated sign-in, auto-closes ~2 seconds after Watch validation (and unconditionally on Activity destroy or the Watch's 10-minute hard session cap), enforces Watch-side `DestinationPolicy` SSRF filtering, and routes solely onto the unauthenticated guest Wi-Fi subnet.

## Reporting a Vulnerability

Please report security issues privately via GitHub Security Advisories rather than opening a public issue.
