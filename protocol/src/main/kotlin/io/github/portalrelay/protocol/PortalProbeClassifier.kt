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
                val resolved = resolveUrl(probeUrl, rawLocation)
                return ProbeResult.CaptivePortal(
                    portalUrl = resolved,
                    statusCode = statusCode,
                    reason = "HTTP $statusCode redirect",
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
            // Some enterprise proxies strip 204 to empty 200; treat cautiously as portal-ish
            // unless body is truly empty on a non-204 endpoint.
            return ProbeResult.Unreachable("HTTP 200 with empty body on generate_204 probe")
        }

        return ProbeResult.Unreachable("Unexpected HTTP status $statusCode")
    }

    private fun resolveUrl(baseUrl: String, location: String): String {
        return try {
            URI(baseUrl).resolve(location).toString()
        } catch (_: Exception) {
            location
        }
    }
}
