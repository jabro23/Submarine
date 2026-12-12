package app.submarine

import app.submarine.core.*
import app.submarine.data.HistoryMetadata
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class HistoryPagesTest {
    private fun events(n:Int)=List(n) { i ->
        Event(chatId="peer",origin=if(i%2==0) "peer" else "self",timestamp=10000L+i,text="test $i")
    }

    @Test fun projectedPagesMatchEagerHistoryWithEditsAlbumsAndCalls() {
        val sample=events(500).toMutableList()
        val album=newId()
        for(i in listOf(126,128,130)) sample[i]=sample[i].copy(albumId=album)
        val delayed=mapOf(sample[2].id to 30001L,sample[4].id to 30000L)
        val calls=listOf(CallLog("a","peer",true,10127L,0,"missed"),CallLog("b","peer",false,10002L,4,"ok"))
        val extras=listOf(sample[12].copy(id=newId(),kind=Kind.EDIT,revision=1,text="revised"),
            sample[55].copy(id=newId(),kind=Kind.DELETE),
            sample[15].copy(id=newId(),kind=Kind.READ,origin="peer",targetAuthor="self"),
            sample[90].copy(id=newId(),kind=Kind.REACTION,targetAuthor="peer",origin="self",text="👍"),
            sample[25].copy(id=newId(),text="duplicate"))
        val state=VaultState(events=sample+extras,callHistory=calls,localTimelineTimes=delayed,
            hiddenMessages=setOf(sample[89].id),delivered=setOf(sample[19].id))
        val expected=messages(state,"peer","self")
        val prefix=events(5000).mapIndexed { i,e -> e.copy(timestamp=1L+i) }
        val rows=messages(state.copy(events=prefix+state.events),"peer","self") as MessagePages
        val timeline=chatTimeline(rows,calls,"peer") as TimelinePages
        val reference=chatTimeline(expected,calls,"peer")
        assertEquals(0,rows.residentRows)
        assertEquals(0,timeline.residentRows)
        assertEquals(reference.last(),timeline.last())
        assertTrue(rows.residentRows<=256)
        assertEquals(reference.map { it.key },timeline.keys.takeLast(reference.size))
        assertEquals(expected,rows.takeLast(expected.size))
        assertEquals(reference,timeline.takeLast(reference.size))
        for(i in timeline.indices step 121) timeline[i]
        assertTrue(rows.residentRows<=512 && timeline.residentRows<=512)
        assertEquals(0,timeline.firstUnread("peer",emptySet()))
        assertEquals(-1,timeline.firstUnread("peer",rows.bases.mapTo(hashSetOf()) { it.id }))
    }

    @Test fun appendingKeepsOldSnapshotsAndFutureClockRules() {
        val base=events(2100)
        val old=EventLog.indexed(base)
        val extra=events(1100)
        var current=old
        for(item in extra) current=current.withEvents(listOf(item))
        assertEquals(base,old)
        assertNull(old.eventById(extra.first().id))
        assertEquals(base+extra,current)
        assertEquals(extra.last(),current.eventById(extra.last().id))
        val future=base.last().copy(id=newId(),timestamp=900000)
        val state=VaultState(events=current.withEvents(listOf(future)))
        assertEquals(12100L,state.nextMessageTime("peer",1))
        assertEquals(15001L,state.copy(localTimelineTimes=mapOf(future.id to 15000L)).nextMessageTime("peer",1))
    }

    @Test fun metadataFragmentsAreLegacyJsonAndOnlyDirtyPartsChange() {
        val parts=mutableMapOf<Int,ByteArray>()
        var previous:HistoryMetadata?=null
        val ids=events(5000).map { it.id }
        val state=VaultState(seen=ids.toSet(),delivered=ids.take(2100).toSet(),
            localTimelineTimes=mapOf(ids[1] to 334L),messageRoutes=mapOf(ids[0] to MessageRoute.DISK),name="Тест 👋")
        fun save(s:VaultState):Int {
            val stripped=s.copy(seen=emptySet(),delivered=emptySet(),localTimelineTimes=emptyMap(),messageRoutes=emptyMap())
            fun json(v:VaultState)=buildJsonObject {
                put("state",codec.encodeToJsonElement(v))
                put("eventCount",2049)
                put("lineCounts",buildJsonObject {})
            }
            val layout=HistoryMetadata()
            var changed=0
            layout.encode(s,json(stripped),previous,4096) { i,bytes -> parts[i]=bytes; changed++ }
            val output=java.io.ByteArrayOutputStream()
            repeat(layout.size) { output.write(parts.getValue(it)) }
            assertEquals(json(s),codec.parseToJsonElement(output.toString("UTF-8")))
            previous=layout
            return changed
        }
        assertTrue(save(state)>50)
        assertEquals(0,save(state))
        assertTrue(save(state.copy(outbox=listOf("new")))<4)
        save(state.copy(seen=emptySet(),delivered=emptySet()))
    }
}
