package app.submarine.net

import org.junit.Assert.*
import org.junit.Test

class DiskListingTest {
    @Test fun oldDirectoriesDoNotHideRecentFilesAcrossPages() {
        val pages=listOf(List(100) { "dir" to 10L },
            listOf("dir" to 1L,"file" to 31L,"file" to 30L,"file" to 29L))
        val entries=pages.flatten().takeWhile { !diskScanFinished(it.first,it.second,30L) }
        assertEquals(listOf(31L,30L),entries.filter { it.first=="file" }.map { it.second })
        assertFalse(diskScanFinished("",1L,30L))
    }
}
