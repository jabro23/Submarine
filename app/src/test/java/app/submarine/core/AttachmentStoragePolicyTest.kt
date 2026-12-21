package app.submarine.core

import org.junit.Assert.*
import org.junit.Test

class AttachmentStoragePolicyTest {
    @Test fun defaultsAndIndependentLimits() {
        val state=VaultState()
        val policy=state.attachmentStoragePolicy
        assertTrue(policy.autoCleanUnused)
        assertEquals(90,policy.unusedDays)
        assertEquals(0,policy.phoneLimitMiB)
        assertEquals(256,policy.phoneMinimumMiB)
        assertEquals(0,policy.diskLimitMiB)
        assertEquals(256,policy.diskMinimumMiB)
        assertTrue(policy.emergencyEnabled)
        assertTrue(policy.preserveGifCache)
        assertEquals(168,policy.archiveAfterHours)
        assertEquals(168,state.attachmentCacheRetentionHours)
        assertFalse(state.autoOffloadAttachments)
        assertEquals(0,state.attachmentOriginalLimitMiB)
        val configured=policy.copy(phoneLimitMiB=512,phoneMinimumMiB=0,diskMinimumMiB=2048)
        assertTrue(configured.phonePressure(513*STORAGE_MIB,4096*STORAGE_MIB))
        assertFalse(configured.phonePressure(256*STORAGE_MIB,0))
        assertTrue(configured.diskPressure(0,1024*STORAGE_MIB))
    }

    @Test fun userMinimumDoesNotDefineIncomingWriteEmergency() {
        val policy=AttachmentStoragePolicy(phoneMinimumMiB=4096)
        assertTrue(policy.phonePressure(0,2048*STORAGE_MIB))
        assertTrue(policy.incomingFits(2048*STORAGE_MIB,20*STORAGE_MIB))
        assertFalse(policy.incomingFits(20*STORAGE_MIB,20*STORAGE_MIB))
    }

    @Test fun retentionStartsAtMissingReferenceAndRespectsGrace() {
        val policy=AttachmentStoragePolicy()
        val now=100*STORAGE_DAY_MS
        assertFalse(policy.unusedEligible(now-89*STORAGE_DAY_MS,now,false))
        assertTrue(policy.unusedEligible(now-90*STORAGE_DAY_MS,now,false))
        assertFalse(policy.unusedEligible(now-6*STORAGE_DAY_MS,now,true))
        assertTrue(policy.unusedEligible(now-7*STORAGE_DAY_MS,now,true))
        assertFalse(policy.copy(unusedDays=0).unusedEligible(1,now,false))
        assertFalse(policy.unusedEligible(0,now,true))
    }

    @Test fun explicitZeroSurvivesSerialization() {
        val original=VaultState(attachmentStoragePolicy=AttachmentStoragePolicy(phoneMinimumMiB=0,diskMinimumMiB=0,unusedDays=0))
        val decoded=codec.decodeFromString<VaultState>(codec.encodeToString(VaultState.serializer(),original))
        assertEquals(original.attachmentStoragePolicy,decoded.attachmentStoragePolicy)
    }
}
