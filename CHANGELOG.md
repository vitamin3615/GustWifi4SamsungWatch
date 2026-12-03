# Changelog

## [1.0.0] - 2026-12-03

### Added
- **`:protocol`**: Pure-JVM RFC 1928 fail-closed SOCKS5 server (`IPv4`, `Domain`, `IPv6`; rejects `BIND`/`UDP ASSOCIATE`), `ChannelHeaderCodec`, `PortalProbeClassifier`, and `PooledChannelTunnelTransport` (4-channel pre-warmed idle pool) with 16 JUnit + MockWebServer tests.
- **`:wear`**: 1-tap Wear OS app (`MainActivity`), Wear OS Quick Tile (`PortalRelayTileService`), `connectedDevice` Foreground Service (`PortalHoldService`), process-scoped `WatchTunnelRouter`, and crash-safe/reboot-safe transactional Plan B shield (`advanced` flavor).
- **`:phone`**: Companion app with pooled `ChannelClientTunnelTransport`, fail-closed `ProxyController` `PortalWebViewActivity` (WebRTC stub, popup support, session-scoped SHA-256 SSL confirmation, media/ad filtering with Lite toggle, Google SSO notice), and 25-channel Bluetooth link diagnostics.
- **Documentation & CI**: Hardware validation report on Samsung Galaxy Watch 9 (Android 17 / SDK 37), security model, GitHub Actions CI & tag-based Release workflows.
