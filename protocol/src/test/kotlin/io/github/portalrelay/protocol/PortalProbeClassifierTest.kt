package io.github.portalrelay.protocol

import org.junit.Assert.assertEquals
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
}
