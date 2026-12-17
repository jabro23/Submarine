package app.submarine.net

import app.submarine.core.Attachment
import app.submarine.core.Event
import app.submarine.core.GroupWire
import app.submarine.core.Kind
import app.submarine.core.RADIOGRAM_PREFIX
import app.submarine.core.SubGroup
import app.submarine.core.VaultState
import app.submarine.core.codec
import app.submarine.core.groupStatusPacketIds
import app.submarine.core.newId
import org.junit.Assert.*
import org.junit.Test

class GroupDeliveryPolicyTest {
    private val now=100_000L
    private val group=newId()
    private fun packet(op:String="meshLine",text:String="",queuedAt:Long=now-500,file:Attachment?=null)=
        Event(chatId="peer",origin="me",kind=Kind.GROUP,timestamp=queuedAt,attachment=file,
            text=codec.encodeToString(GroupWire.serializer(),GroupWire(op,group,value=text)))

    @Test fun activeRouteGetsAHeadStartForTextRadiogramsAndReactionsOnly() {
        for(event in listOf(packet(),packet(text=RADIOGRAM_PREFIX+"Тест"),packet(op="meshReaction"))) {
            assertTrue(waitForDirectGroupReceipt(event,now,activeRoute=true))
            assertFalse(waitForDirectGroupReceipt(event,now,activeRoute=false))
            assertFalse(waitForDirectGroupReceipt(event,now+GROUP_DIRECT_HEAD_START_MS,activeRoute=true))
        }
        val attachment=Attachment(newId(),"photo.jpg","image/jpeg",100,"digest")
        assertFalse(packet(file=attachment).canUseInternetMessages())
        assertFalse(waitForDirectGroupReceipt(packet(file=attachment),now,activeRoute=true))
        assertFalse(waitForDirectGroupReceipt(packet(op="meshMembership"),now,activeRoute=true))
    }

    @Test fun diskWakeIsOnlyAllowedForCurrentMembersWithHybridSupport() {
        val members=setOf("me","peer","older")
        val chat=SubGroup(group,"me","Test",members,hybridFeedPeers=setOf("peer"))
        val state=VaultState(groups=listOf(chat))
        assertTrue(state.canNotifyGroupDisk("me","peer",group))
        assertFalse(state.canNotifyGroupDisk("me","older",group))
        assertFalse(state.canNotifyGroupDisk("me","peer",newId()))
        assertFalse(state.copy(groups=listOf(chat.copy(members=members-"peer")))
            .canNotifyGroupDisk("me","peer",group))
    }

    @Test fun smallGroupsUseOnePublicationOnlyForNewClients() {
        val chat=SubGroup(group,"me","Test",setOf("me","peer","older"),
            sharedFeedPeers=setOf("peer","older"),hybridFeedPeers=setOf("peer"))
        assertTrue(chat.canShareFeed("me","peer"))
        assertFalse(chat.canShareFeed("me","older"))
        assertFalse(chat.copy(members=setOf("me","peer")).canShareFeed("me","peer"))
        assertTrue(chat.copy(members=chat.members+(1..8).map { "member-$it" }).canShareFeed("me","older"))
    }

    @Test fun canceledRouteDoesNotKeepAConfirmedRadiogramInTheQueue() {
        assertEquals(listOf("ack","pending"),
            groupStatusPacketIds(listOf("old","ack","pending"),setOf("pending"),setOf("ack")))
    }
}
