package app.submarine

import app.submarine.net.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress

class WebLinkPreviewTest {
    @Test fun previewBlocklistRejectsInternalAndReservedRanges() {
        listOf("127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "100.64.0.1",
            "169.254.1.1", "198.18.0.1", "192.0.0.1", "192.0.2.1", "198.51.100.1",
            "203.0.113.1", "240.0.0.1", "255.255.255.255", "::1", "fc00::1", "fe80::1",
            "2001:db8::1").forEach { value ->
            assertTrue(value, blockedPreviewAddress(InetAddress.getByName(value)))
        }
        listOf("8.8.8.8", "1.1.1.1", "2606:4700:4700::1111").forEach { value ->
            assertFalse(value, blockedPreviewAddress(InetAddress.getByName(value)))
        }
    }

    @Test fun metadataWorksWithReorderedAttributesAndRelativeThumbnail() {
        val html="""<title>Site</title><meta content='News article' property="og:title"><meta name="twitter:image" content="/cover.jpg">"""
        assertEquals("News article" to "/cover.jpg",pageInfo(html))
        assertEquals("Site" to "",pageInfo("<title>Site</title>"))
    }
    @Test fun linkInSentenceKeepsBalancedParenthesis() {
        assertEquals("https://example.org/wiki/A_(B)", firstWebLink("Статья (https://example.org/wiki/A_(B))."))
        assertNull(firstWebLink("https://login@example.org/a"))
    }
}
