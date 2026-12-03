package io.github.portalrelay.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PortalProbeClassifierTest {

    @Test
    fun classifies204AsValidated() {
        val result = PortalProbeClassifier.classify(
            probeUrl = PortalPaths.DEFAULT_PROBE_URL,
            statusCode = 204,
            locationHeader = null,
            bodySnippet = "",
        )
        assertEquals(ProbeResult.Validated, result)
    }

    @Test
    fun classifies302WithAbsoluteLocation() {
        val result = PortalProbeClassifier.classify(
            probeUrl = PortalPaths.DEFAULT_PROBE_URL,
            statusCode = 302,
            locationHeader = "https://guest.hotel.local/login?next=1",
            bodySnippet = "",
        )
        assertTrue(result is ProbeResult.CaptivePortal)
        assertEquals("https://guest.hotel.local/login?next=1", (result as ProbeResult.CaptivePortal).portalUrl)
    }

    @Test
    fun resolvesRelativeLocation() {
        val result = PortalProbeClassifier.classify(
            probeUrl = "http://192.168.10.1/generate_204",
            statusCode = 302,
            locationHeader = "/portal/terms?mac=aa:bb",
            bodySnippet = "",
        )
        assertTrue(result is ProbeResult.CaptivePortal)
        assertEquals("http://192.168.10.1/portal/terms?mac=aa:bb", (result as ProbeResult.CaptivePortal).portalUrl)
    }

    @Test
    fun classifies200HtmlInjection() {
        val result = PortalProbeClassifier.classify(
            probeUrl = PortalPaths.DEFAULT_PROBE_URL,
            statusCode = 200,
            locationHeader = null,
            bodySnippet = "<html><meta http-equiv='refresh' content='0;url=http://10.0.0.1/splash'></html>",
        )
        assertTrue(result is ProbeResult.CaptivePortal)
        assertEquals(PortalPaths.DEFAULT_PROBE_URL, (result as ProbeResult.CaptivePortal).portalUrl)
    }

    @Test
    fun classifies500AsUnreachable() {
        val result = PortalProbeClassifier.classify(
            probeUrl = PortalPaths.DEFAULT_PROBE_URL,
            statusCode = 502,
            locationHeader = null,
            bodySnippet = "Bad Gateway",
        )
        assertTrue(result is ProbeResult.Unreachable)
    }

    @Test
    fun rejectsDisallowedUrlSchemesAndOversizedUrls() {
        val badUrls = listOf(
            "javascript:alert(1)",
            "file:///etc/hosts",
            "content://io.github.portalrelay.provider/secret",
            "intent://scan/#Intent;scheme=zxing;end",
            "data:text/html,<h1>phish</h1>",
            "http://example.com/" + "a".repeat(PortalPaths.MAX_PORTAL_URL_LENGTH),
            "",
        )
        for (bad in badUrls) {
            assertNull("Expected sanitizeAbsoluteHttpUrl to reject $bad", PortalProbeClassifier.sanitizeAbsoluteHttpUrl(bad))
            val result = PortalProbeClassifier.classify(
                probeUrl = PortalPaths.DEFAULT_PROBE_URL,
                statusCode = 302,
                locationHeader = bad,
                bodySnippet = null,
            )
            assertTrue(result is ProbeResult.CaptivePortal)
            assertEquals(PortalPaths.DEFAULT_PROBE_URL, (result as ProbeResult.CaptivePortal).portalUrl)
        }
    }

    @Test
    fun stripsUserInfoWhilePreservingPercentEncodedQuery() {
        val cleaned = PortalProbeClassifier.sanitizeAbsoluteHttpUrl(
            "https://trusted.com:pass@portal.guest.local:8443/login?token=a%2Bb&next=%2Fok"
        )
        assertEquals("https://portal.guest.local:8443/login?token=a%2Bb&next=%2Fok", cleaned)
    }

    @Test
    fun formatHostForDisplayMasksTokensAndUserInfo() {
        val display = PortalProbeClassifier.formatHostForDisplay(
            "https://user:pw@portal.guest.local:8443/login?mac=aa:bb:cc:dd:ee:ff&token=secret123"
        )
        assertEquals("https://portal.guest.local:8443", display)
        assertEquals("captive portal", PortalProbeClassifier.formatHostForDisplay("javascript:alert(1)"))
    }
}
