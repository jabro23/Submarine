package app.submarine.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class AlbumColumnsTest {
    @Test fun plannedPhotosStayInPlaceFromFirstArrival() {
        val random=kotlin.random.Random(208)
        for(count in 2..10) repeat(100) {
            val ratios=List(count) { listOf(50,75,100,104,150,178).random(random) }
            val order=ratios.indices.shuffled(random)
            val complete=plannedPhotoSlots(ratios,ratios.indices.toList(),270,6)
            for(size in 1..count) {
                val positions=order.take(size)
                val slots=plannedPhotoSlots(ratios,positions,270,6)
                assertEquals(positions.map { complete[it] },slots.take(size))
                assertEquals(complete.toSet(),slots.toSet())
                assertEquals(count,slots.size)
            }
        }
    }

    @org.junit.Test fun tallPhotoFillsTheSideOfTwoSquares() {
        val cells=photoBand(listOf(1f,1f,.5f),270,6)
        assertEquals(0,cells[0].x)
        assertEquals(0,cells[1].x)
        assertEquals(cells[0].height+6,cells[1].y)
        assertEquals(cells[1].y+cells[1].height,cells[2].height)
        assertEquals(270,cells[2].x+cells[2].width)
        assertEquals(.5f,cells[2].width.toFloat()/cells[2].height,.01f)
    }

    @org.junit.Test fun newPhotoDoesNotMoveDisplayedPair() {
        val grid=AlbumPhotoGrid()
        val first=grid.arrange(listOf("a","b"),listOf(1f,1.04f),270,6)
        assertEquals(first[0].width,first[1].width)
        assertEquals(first[0].height,first[1].height)
        val later=grid.arrange(listOf("a","b","c"),listOf(1f,1.04f,.5f),270,6)
        assertEquals(first,later.take(2))
        assertEquals(270,later[2].width)
        assertEquals(first[0].height+6,later[2].y)
    }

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
