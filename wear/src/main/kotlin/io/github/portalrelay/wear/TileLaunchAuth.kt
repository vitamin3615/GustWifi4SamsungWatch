package io.github.portalrelay.wear

import android.content.Context
import android.content.Intent
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Per-install authentication token attached by [PortalRelayTileService] when launching
 * [MainActivity] with [MainActivity.EXTRA_AUTO_CONNECT]. Prevents untrusted third-party
 * apps on the watch from triggering privileged Plan B settings changes via exported intents.
 */
internal object TileLaunchAuth {
    private const val PREFS = "portalrelay_tile_auth"
    private const val KEY_TOKEN = "tile_launch_token"
    const val EXTRA_TILE_TOKEN = "io.github.portalrelay.wear.TILE_TOKEN"

    @Synchronized
    fun getOrCreateToken(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_TOKEN, null)
        if (!existing.isNullOrBlank()) return existing
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        prefs.edit().putString(KEY_TOKEN, token).commit()
        return token
    }

    fun verify(context: Context, intent: Intent?): Boolean {
        val provided = intent?.getStringExtra(EXTRA_TILE_TOKEN)
        if (provided.isNullOrEmpty()) return false
        val expected = context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_TOKEN, null)
            ?: return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            provided.toByteArray(Charsets.UTF_8),
        )
    }
}
