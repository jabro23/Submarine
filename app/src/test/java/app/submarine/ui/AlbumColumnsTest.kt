package app.submarine.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class AlbumColumnsTest {
    @Test fun thirdPhotoUsesShorterColumn() {
        assertEquals(listOf(0 to 0,1 to 0,1 to 86),albumColumnOffsets(listOf(180,80,70),6))
        assertEquals(listOf(0 to 0,1 to 0,0 to 86),albumColumnOffsets(listOf(80,180,70),6))
    }

    @Test fun equalAndMixedHeightsPreserveOrderAndSpacing() {
        assertEquals(listOf(0 to 0,1 to 0,0 to 106,1 to 106),albumColumnOffsets(List(4) { 100 },6))
        assertEquals(listOf(0 to 0,1 to 0,1 to 66,1 to 132,0 to 206),albumColumnOffsets(listOf(200,60,60,90,120),6))
    }
    @org.junit.Test fun commonReactionsArePerActorAndPerEmoji() {
        val a=mapOf("a" to "❤️ 👍","b" to "👍")
        val b=mapOf("a" to "❤️","c" to "👍")
        org.junit.Assert.assertEquals(mapOf("a" to "❤️"),commonAlbumReactions(listOf(a,b)))
        org.junit.Assert.assertTrue(commonAlbumReactions(listOf(a,b,emptyMap())).isEmpty())
        org.junit.Assert.assertTrue(commonAlbumReactions(listOf(a)).isEmpty())
    }
}
