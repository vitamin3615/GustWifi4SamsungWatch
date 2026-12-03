# Changelog

## [1.0.1] - 2026-12-03

### Security
- **URL Scheme & Notification Redaction**: Enforced strict `http`/`https`-only portal URL validation (max 4,096 chars, userinfo stripped) across `PortalProbeClassifier`, `PhoneDataLayerService`, `PhoneMainActivity`, and `PortalWebViewActivity.shouldOverrideUrlLoading`. Masked query strings/tokens in Watch logs and `VISIBILITY_PRIVATE` Phone notifications.
- **Watch-Side SSRF Egress Filter**: Added `DestinationPolicy` in `:protocol` and enforced it post-DNS and on IP literals in `WatchTunnelRouter`, blocking loopback (`127.0.0.0/8`, `::1`, `::ffff:127.0.0.1`), link-local/metadata (`169.254.0.0/16`, `fe80::/10`), multicast/broadcast, Watch interface IPs, and non-web daemon ports (e.g., ADB `5555`, SSH `22`).
- **Fail-Closed `ProxyController` & Ephemeral WebView**: Added `.removeImplicitRules()`, `singleTask` launch mode, `configChanges` retention, generation-scoped proxy ownership, ordered WebView-before-proxy teardown, `LOAD_NO_CACHE`, and per-session clearing of cookies, `WebStorage`, HTTP cache, and SSL preferences. Auto-closes the phone SOCKS5 listener ~2 seconds after Watch validation.
- **Hardened SSL Prompts, Popups & WebRTC Stubbing**: Restricted `onReceivedSslError` prompts to the active main-frame host with valid SHA-256 fingerprints and single-dialog throttling; gated popups on `isUserGesture` (max 1 popup with visible origin bar & Close button); expanded WebRTC stubbing with an `onPageStarted` fallback; added `[HTTPS]`/`[HTTP]` origin banner.
- **Watch Privilege & Resource Hardening**: Added per-install `TileLaunchAuth` token to authenticate `EXTRA_AUTO_CONNECT` from `PortalRelayTileService`; moved Plan B state to Device-Protected Storage with `LOCKED_BOOT_COMPLETED`, `setAndAllowWhileIdle`, `@Synchronized`, and a 10-minute hard ceiling; isolated `WatchTunnelRouter` on a bounded thread pool with socket timeouts and session-end abort; scoped Watch cleartext HTTP via `network_security_config.xml`; replaced `SimpleDateFormat` with `DateTimeFormatter`.
- **Protocol & CI/CD Supply Chain Hardening**: Added connection concurrency caps, handshake/idle timeouts, and active-socket cleanup to `Socks5Server` and `PooledChannelTunnelTransport`; pinned all GitHub Actions to immutable commit SHAs with least-privilege job separation, `env:` keystore passwords, `gh release create`, and `SHA256SUMS.txt` verification; hardened local spike tools (`127.0.0.1` default, `ThreadingHTTPServer`, POST reset, MAC/query log redaction).

## [1.0.0] - 2026-12-03

### Added
- **`:protocol`**: Pure-JVM RFC 1928 fail-closed SOCKS5 server (`IPv4`, `Domain`, `IPv6`; rejects `BIND`/`UDP ASSOCIATE`), `ChannelHeaderCodec`, `PortalProbeClassifier`, and `PooledChannelTunnelTransport` (4-channel pre-warmed idle pool) with 16 JUnit + MockWebServer tests.
- **`:wear`**: 1-tap Wear OS app (`MainActivity`), Wear OS Quick Tile (`PortalRelayTileService`), `connectedDevice` Foreground Service (`PortalHoldService`), process-scoped `WatchTunnelRouter`, and crash-safe/reboot-safe transactional Plan B shield (`advanced` flavor).
- **`:phone`**: Companion app with pooled `ChannelClientTunnelTransport`, fail-closed `ProxyController` `PortalWebViewActivity` (WebRTC stub, popup support, session-scoped SHA-256 SSL confirmation, media/ad filtering with Lite toggle, Google SSO notice), and 25-channel Bluetooth link diagnostics.
- **Documentation & CI**: Hardware validation report on Samsung Galaxy Watch 9 (Android 17 / SDK 37), security model, GitHub Actions CI & tag-based Release workflows.
