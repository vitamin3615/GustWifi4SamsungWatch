package io.github.portalrelay.wear

import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.material.ChipColors
import androidx.wear.protolayout.material.CompactChip
import androidx.wear.protolayout.material.Text
import androidx.wear.protolayout.material.Typography
import androidx.wear.protolayout.material.layouts.PrimaryLayout
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Wear OS Quick Tile for 1-tap guest Wi-Fi sign-in right from the watch face carousel.
 */
class PortalRelayTileService : TileService() {

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest,
    ): ListenableFuture<TileBuilders.Tile> {
        val deviceParams: DeviceParametersBuilders.DeviceParameters =
            requestParams.deviceConfiguration

        val launchAction = ActionBuilders.LaunchAction.Builder()
            .setAndroidActivity(
                ActionBuilders.AndroidActivity.Builder()
                    .setPackageName(packageName)
                    .setClassName(MainActivity::class.java.name)
                    .addKeyToExtraMapping(
                        MainActivity.EXTRA_AUTO_CONNECT,
                        ActionBuilders.booleanExtra(true),
                    )
                    .addKeyToExtraMapping(
                        TileLaunchAuth.EXTRA_TILE_TOKEN,
                        ActionBuilders.stringExtra(TileLaunchAuth.getOrCreateToken(this)),
                    )
                    .build()
            )
            .build()

        val clickable = ModifiersBuilders.Clickable.Builder()
            .setId("connect_guest_wifi")
            .setOnClick(launchAction)
            .build()

        val state = PortalHoldService.state.value
        val statusText = when (state.phase) {
            RelayPhase.IDLE -> "Sign in via phone"
            RelayPhase.WAITING_FOR_WIFI -> "Join guest Wi-Fi"
            RelayPhase.PORTAL_DETECTED -> "Check your phone"
            RelayPhase.VALIDATED -> "Wi-Fi connected"
        }

        val layout = PrimaryLayout.Builder(deviceParams)
            .setPrimaryLabelTextContent(
                Text.Builder(this, "PortalRelay")
                    .setTypography(Typography.TYPOGRAPHY_CAPTION1)
                    .setColor(argb(0xFF38BDF8.toInt()))
                    .build()
            )
            .setContent(
                Text.Builder(this, statusText)
                    .setTypography(Typography.TYPOGRAPHY_BODY1)
                    .setColor(argb(0xFFFFFFFF.toInt()))
                    .build()
            )
            .setPrimaryChipContent(
                CompactChip.Builder(this, "Connect", clickable, deviceParams)
                    .setChipColors(ChipColors(argb(0xFF0284C7.toInt()), argb(0xFFFFFFFF.toInt())))
                    .build()
            )
            .build()

        val tile = TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            .setTileTimeline(
                TimelineBuilders.Timeline.fromLayoutElement(layout as LayoutElementBuilders.LayoutElement)
            )
            .build()

        return Futures.immediateFuture(tile)
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest,
    ): ListenableFuture<ResourceBuilders.Resources> {
        return Futures.immediateFuture(
            ResourceBuilders.Resources.Builder()
                .setVersion(RESOURCES_VERSION)
                .build()
        )
    }

    companion object {
        private const val RESOURCES_VERSION = "1"
    }
}
