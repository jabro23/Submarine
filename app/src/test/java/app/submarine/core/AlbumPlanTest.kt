package app.submarine.core

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class AlbumPlanTest {
    private val photo=Attachment(newId(),"test.jpg","image/jpeg",1,"hash")
    private val album=newId()
    private val ratios=listOf(100,100,50,178)

    @Test fun cancellationRemovesOnlyTheRequestedSlotRegardlessOfArrivalOrder() {
        val author=newId()
        val chat=newId()
        val event=Event(chatId=chat,origin=author,albumId=album,attachment=photo,
            targetAuthor=AlbumPlan(ratios,2).encode())
        val cancel=AlbumCancellation(album,1)
        val marker=Event(chatId=chat,origin=author,kind=Kind.DELETE,revision=1,targetAuthor=cancel.encode())
        for(events in listOf(listOf(event,marker),listOf(marker,event,marker))) {
            val result=messages(VaultState(events=events),chat,newId()).single()
            assertEquals(AlbumPlan(listOf(100,50,178),1),result.base.photoPlan())
        }
        val group=SubGroup(chat,author,"Album",setOf(author)).cancelPhoto(author,cancel)
        val line=GroupLine(newId(),author,"User","",1L,photo,album=GroupAlbumPart(album,2,event.targetAuthor))
        assertEquals(AlbumPlan(listOf(100,50,178),1),line.asMessage(group).base.photoPlan())
        assertEquals(event.photoPlan(),line.copy(author=newId()).asMessage(group).base.photoPlan())
        assertEquals("",AlbumPlan(listOf(100,50),1).without(setOf(0)))
        assertNull(AlbumCancellation.parse("cancel-photo:$album:10"))
    }

    @Test fun groupPlanSurvivesForwardingByAdmin() {
        val part=GroupAlbumPart(album,2,AlbumPlan(ratios,2).encode())
        val group=newId()
        val packet=GroupWire("say",group,members=setOf(part.wireToken()))
        assertEquals(part,packet.albumPart(photo))
        val line=GroupLine(newId(),newId(),"User","",1L,photo,album=part)
        for(op in listOf("line","meshLine")) {
            val wire=GroupWire(op,group,line=line).forTransport()
            assertNull(wire.line?.album)
            assertEquals(part,wire.albumPart(photo))
        }
        assertEquals(GroupAlbumPart(album,2),packet.copy(members=setOf("album:$album:2")).albumPart(photo))
        assertEquals(GroupAlbumPart(album,1),packet.copy(members=setOf("album:$album:${part.layout}:1")).albumPart(photo))
    }

    @Test fun privateAlbumHasStableKeyAndRejectsConflictingPlans() {
        val base=Event(chatId=newId(),origin=newId(),albumId=album,attachment=photo)
        fun message(position:Int):Message {
            val event=base.copy(id=newId(),targetAuthor=AlbumPlan(ratios,position).encode())
            val decoded=Json.decodeFromString(Event.serializer(),Json.encodeToString(Event.serializer(),event))
            return Message(decoded,"",false,false,false,false)
        }
        val third=message(2)
        val first=message(0)
        assertEquals(first.base.timelineKey(),third.base.timelineKey())
        assertEquals(ratios,listOf(third).albumPlan())
        assertEquals(ratios,listOf(third,first).albumPlan())
        assertNull(listOf(third,message(2)).albumPlan())
        assertNull(listOf(third,first.copy(base=base)).albumPlan())
        assertNull(AlbumPlan.parse("photo-v1:100.50:2"))
        assertNull(AlbumPlan.parse("photo-v1:100.0:0"))
    }
}
