package app.submarine

import app.submarine.core.*
import app.submarine.data.decisionBatch
import app.submarine.data.waitsForRoster
import app.submarine.net.completeSmallPacket
import app.submarine.net.digest
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class DeliveryRecoveryTest {
    @Test fun meshBeforeRosterIsDeferredUntilMembershipCatchesUp() {
        val group=SubGroup("group","admin","Chat",setOf("admin","me"),version=1)
        val current=group.copy(version=2,members=group.members+"peer")
        for(wire in listOf(GroupWire("meshLine",group.id,version=2),
            GroupWire("meshReaction",group.id,members=setOf("2")))) {
            assertTrue(wire.waitsForRoster(null))
            assertTrue(wire.waitsForRoster(group))
            assertTrue(wire.waitsForRoster(current.copy(invited=true)))
            assertFalse(wire.waitsForRoster(current))
            assertFalse(wire.waitsForRoster(group.copy(closed=true)))
        }
        assertFalse(GroupWire("invite",group.id).waitsForRoster(null))
    }

    @Test fun repeatedFailuresDoNotStarveLaterDecisionsAfterRestart() {
        val choices=List(21) { i ->
            InvitationDecision(GroupJoinReview("url","r$i",Invitation(fingerprint="p$i",name="n",hosts=emptyList())),true,"g")
        }
        val schedule=mutableMapOf<String,Long>()
        val first=decisionBatch(choices,schedule,100)
        assertEquals(choices.take(10),first)
        first.forEach { schedule[it.review.request]=130 }
        assertEquals(choices.drop(10).take(10),decisionBatch(choices,schedule.toMap(),101))
        assertEquals(choices.drop(10).take(10),decisionBatch(choices,schedule.toMap(),150))
        assertTrue(decisionBatch(first,schedule,129).isEmpty())
        assertEquals(first,decisionBatch(first,schedule,130))
    }

    @Test fun commitRequiresAllPartsAndMatchingHash() {
        val data=ByteArray(350) { it.toByte() }
        val hash=digest(data)
        val blocks=Base64.getUrlEncoder().withoutPadding().encodeToString(data).chunked(220)
        val names=blocks.mapIndexed { i,b -> "g${hash.take(12)}_p00${i}_$b" }.toSet()
        val commit="done_${blocks.size}_$hash"
        assertNull(completeSmallPacket(setOf(commit)))
        assertNull(completeSmallPacket(names.drop(1).toSet()+commit))
        assertNull(completeSmallPacket(names.drop(1).toSet()+commit+"g${hash.take(12)}_p000_AAAA"))
        assertArrayEquals(data,completeSmallPacket(names+commit+"done_bad"))
        assertArrayEquals(data,completeSmallPacket(names.map { it.drop(14) }.toSet()+commit))
    }
}
