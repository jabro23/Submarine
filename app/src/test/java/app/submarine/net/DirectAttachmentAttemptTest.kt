package app.submarine.net

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DirectAttachmentAttemptTest {
    @Test fun congestionNeverEnablesDiskFallback()=runBlocking {
        val result=attemptDirectAttachment({ DirectAttachmentAttempt.BUSY },{ DirectAttachmentAttempt.UNAVAILABLE })
        assertEquals(DirectAttachmentAttempt.BUSY,result)
        assertTrue(result.defersCloud)
        assertTrue(attemptDirectAttachment({ DirectAttachmentAttempt.FAILED },{ DirectAttachmentAttempt.BUSY }).defersCloud)
    }

    @Test fun busyPreferredChannelAllowsReadyAlternative()=runBlocking {
        assertEquals(DirectAttachmentAttempt.DELIVERED,
            attemptDirectAttachment({ DirectAttachmentAttempt.BUSY },{ DirectAttachmentAttempt.DELIVERED }))
    }

    @Test fun existingTransferDoesNotStartAlternative()=runBlocking {
        assertEquals(DirectAttachmentAttempt.IN_PROGRESS,
            attemptDirectAttachment({ DirectAttachmentAttempt.IN_PROGRESS },{ error("Duplicate transfer") }))
    }

    @Test fun onlyActualFailureOrUnavailableAllowCloud()=runBlocking {
        assertFalse(attemptDirectAttachment({ DirectAttachmentAttempt.FAILED },{ DirectAttachmentAttempt.UNAVAILABLE }).defersCloud)
        assertFalse(attemptDirectAttachment({ DirectAttachmentAttempt.UNAVAILABLE },{ DirectAttachmentAttempt.UNAVAILABLE }).defersCloud)
    }
}
