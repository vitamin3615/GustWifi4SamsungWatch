package io.github.portalrelay.protocol

import java.net.URI

/**
 * Classification result for a plain-HTTP captive portal connectivity probe.
 */
sealed class ProbeResult {
    /** HTTP 204 No Content: captive portal is cleared and internet is reachable. */
    data object Validated : ProbeResult()

    /** Redirect (30x) or injected HTML response (200 with body): portal sign-in required. */
    data class CaptivePortal(
        val portalUrl: String,
        val statusCode: Int,
        val reason: String,
    ) : ProbeResult()

    /** Probe failed or returned an unexpected non-portal response. */
    data class Unreachable(val reason: String) : ProbeResult()
}

/**
 * Classifies plain-HTTP connectivity probe responses (executed with redirects disabled).
 * Strictly enforces http/https schemes and length limits on redirect Locations so rogue APs
 * cannot inject file://, content://, javascript:, or intent:// URLs into the companion WebView.
 */
object PortalProbeClassifier {
    fun classify(
        probeUrl: String,
        statusCode: Int,
        locationHeader: String?,
        bodySnippet: String?,
    ): ProbeResult {
        if (statusCode == 204) {
            return ProbeResult.Validated
        }

        if (statusCode in setOf(301, 302, 303, 307, 308)) {
            val rawLocation = locationHeader?.trim().orEmpty()
            if (rawLocation.isNotEmpty()) {
                val safeResolved = resolveSafeHttpUrl(probeUrl, rawLocation)
                if (safeResolved != null) {
                    return ProbeResult.CaptivePortal(
                        portalUrl = safeResolved,
                        statusCode = statusCode,
                        reason = "HTTP $statusCode redirect",
                    )
                }
                return ProbeResult.CaptivePortal(
                    portalUrl = probeUrl,
                    statusCode = statusCode,
                    reason = "HTTP $statusCode redirect with disallowed/invalid URL (using probe URL)",
                )
            }
            return ProbeResult.CaptivePortal(
                portalUrl = probeUrl,
                statusCode = statusCode,
                reason = "HTTP $statusCode without Location header",
            )
        }

        if (statusCode == 200) {
            val trimmed = bodySnippet?.trim().orEmpty()
            if (trimmed.isNotEmpty()) {
                return ProbeResult.CaptivePortal(
                    portalUrl = probeUrl,
                    statusCode = statusCode,
                    reason = "HTTP 200 captive HTML/meta-refresh injection",
                )
            }
            return ProbeResult.Unreachable("HTTP 200 with empty body on generate_204 probe")
        }

        return ProbeResult.Unreachable("Unexpected HTTP status $statusCode")
    }

    /**
     * Validates a candidate portal URL (standalone or relative to [baseUrl]).
     * Allows only http/https with a non-empty host and length <= [PortalPaths.MAX_PORTAL_URL_LENGTH],
     * stripping embedded userinfo to prevent notification/UI spoofing.
     */
    fun resolveSafeHttpUrl(baseUrl: String, location: String): String? {
        if (location.length > PortalPaths.MAX_PORTAL_URL_LENGTH) return null
        return runCatching {
            val resolved = URI(baseUrl).resolve(location)
            validateHttpUri(resolved)
        }.getOrNull()
    }

    /**
     * Validates an absolute URL string received over IPC / user input.
     */
    fun sanitizeAbsoluteHttpUrl(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim() ?: return null
        if (trimmed.isEmpty() || trimmed.length > PortalPaths.MAX_PORTAL_URL_LENGTH) return null
        return runCatching {
            validateHttpUri(URI(trimmed))
        }.getOrNull()
    }

    /**
     * Formats a URL safely for logs or lockscreen notifications (scheme + host only,
     * stripping userinfo, query tokens, MAC addresses, and fragments).
     */
    fun formatHostForDisplay(rawUrl: String?): String {
        val trimmed = rawUrl?.trim() ?: return "captive portal"
        return runCatching {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase()
            val host = uri.host
            if ((scheme == "http" || scheme == "https") && !host.isNullOrBlank()) {
                val portSuffix = if (uri.port > 0) ":${uri.port}" else ""
                "$scheme://$host$portSuffix"
            } else {
                "captive portal"
            }
        }.getOrDefault("captive portal")
    }

    private fun validateHttpUri(uri: URI): String? {
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host
        if (host.isNullOrBlank()) return null

        // Rebuild without userinfo to prevent credential/host spoofing (e.g. google.com@evil.test)
        // preserving exact raw percent-encoding in path/query/fragment.
        val clean = if (uri.rawUserInfo != null) {
            val portPart = if (uri.port > 0) ":${uri.port}" else ""
            val pathPart = uri.rawPath.orEmpty()
            val queryPart = uri.rawQuery?.let { "?$it" }.orEmpty()
            val fragPart = uri.rawFragment?.let { "#$it" }.orEmpty()
            val bracketHost = if (host.contains(':') && !host.startsWith('[')) "[$host]" else host
            URI("$scheme://$bracketHost$portPart$pathPart$queryPart$fragPart")
        } else {
            uri
        }
        val result = clean.toASCIIString()
        return result.takeIf { it.length <= PortalPaths.MAX_PORTAL_URL_LENGTH }
    }
}
