# Keep WearableListenerService and TileService subclasses referenced in AndroidManifest.xml
-keep class io.github.portalrelay.wear.WatchDataLayerService { *; }
-keep class io.github.portalrelay.wear.PortalRelayTileService { *; }
-keep class io.github.portalrelay.wear.PortalHoldService { *; }
-keep class io.github.portalrelay.wear.CaptiveModeRestoreReceiver { *; }
