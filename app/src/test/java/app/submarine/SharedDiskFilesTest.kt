package app.submarine

import app.submarine.net.SharedDiskFile
import app.submarine.net.expired
import app.submarine.net.sharedName
import org.junit.Assert.*
import org.junit.Test

class SharedDiskFilesTest {
    @Test fun onlyLegacyShareNamesAreManaged() {
        val prefix="submarine-share-12345678-abcd-4def-8888-123456789abc-"
        assertEquals("Отчёт_1.pdf",sharedName.matchEntire(prefix+"Отчёт_1.pdf")?.groupValues?.get(1))
        for(name in listOf(prefix+"../other","submarine-share-notes","submarine-12345678-abcd-4def-8888-123456789abc")) assertFalse(sharedName.matches(name))
    }
    @Test fun retentionUsesUploadTimeAndSkipsUnknownDates() {
        val file=SharedDiskFile("key","name",50,1000)
        for(days in listOf(1,3,7,30)) {
            val deadline=file.created+days*86_400_000L
            assertFalse(file.expired(days,deadline-1))
            assertTrue(file.expired(days,deadline))
            assertFalse(file.copy(created=0).expired(days,deadline))
            assertFalse(file.expired(0,deadline))
        }
    }
}
