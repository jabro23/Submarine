package app.submarine

import app.submarine.net.*
import org.junit.Assert.*
import org.junit.Test

class WebLinkPreviewTest {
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
