package app.submarine.core
import org.junit.Assert.*
import org.junit.Test
class ChatTimelineTest {
    @Test fun coalesceOnlySupersededRoutePackets() {
        fun packet(version:Long,peer:String="bot",group:String="g",op:String="meshRouteRelay")=
            Event(chatId=peer,origin="me",kind=Kind.GROUP,text=codec.encodeToString(GroupWire.serializer(),
                GroupWire(op,group,author="a",members=setOf("a","me","bot"),version=version)))
        val keep=listOf(packet(9),packet(1,"other"),packet(1,group="other"),packet(1,op="meshRoster"),
            packet(2,op="meshRoster"),Event(chatId="bot",origin="me",text="msg"))
        val all=listOf(packet(3))+keep+packet(8)+packet(2,op="meshRoster")
        val state=VaultState(events=all,outbox=all.map { it.id }).coalesceRouteUpdates("me")
        assertEquals(keep.map { it.id },state.outbox)
        assertSame(all,state.events)
        assertSame(state,state.coalesceRouteUpdates("me"))
    }

    @Test fun groupUploadTracksMemberAndAdminPacketsSeparatelyFromReactions() {
        fun packet(op:String,to:String,line:GroupLine?=null)=Event(chatId=to,origin="me",kind=Kind.GROUP,
            text=codec.encodeToString(GroupWire.serializer(),GroupWire(op,"group",line=line)))
        val say=packet("say","admin")
        val own=GroupLine("line-id","me","Me","Hello",0L)
        val a=packet("line","a",own)
        val b=packet("line","b",own)
        val map=groupLinePackets(listOf(say,a,b,packet("mark","a",own)),"group","me")
        assertEquals(listOf(say.id),map[groupLineId(say)])
        val ids=map.getValue(own.id)
        assertEquals(listOf(a.id,b.id),ids)
        assertEquals(DeliveryStage.PARTIAL,groupDelivery(ids,setOf(a.id),emptySet()))
        assertEquals(DeliveryStage.PARTIAL,groupDelivery(ids,emptySet(),setOf(a.id)))
        assertEquals(DeliveryStage.QUEUED,groupDelivery(ids,emptySet(),emptySet()))
        assertEquals(DeliveryStage.UPLOADED,groupDelivery(ids,setOf(a.id),setOf(b.id)))
        assertEquals(DeliveryStage.DELIVERED,groupDelivery(ids,emptySet(),ids.toSet()))
        assertNull(groupDelivery(emptyList(),emptySet(),emptySet()))
    }

    @Test fun groupPacketHistoryKeepsKnownRoutesBetweenGroupVisitsAndNewEvents() {
        fun packet(group:String,line:String)=Event(chatId="peer",origin="me",kind=Kind.GROUP,
            text=codec.encodeToString(GroupWire.serializer(),GroupWire("meshLine",group,
                line=GroupLine(line,"me","Me","Text",0L))))
        val family=packet("family","first")
        val aquarium=packet("aquarium","first")
        val events=listOf(family,aquarium)
        val previous=GroupPacketHistory(emptyList(),emptyMap()).update(events,"me")
        assertEquals(listOf(family.id),previous.index["family"]?.get("first"))
        assertEquals(listOf(aquarium.id),previous.index["aquarium"]?.get("first"))
        val ordinary=Event(chatId="peer",origin="me",text="Hello")
        val updated=previous.update(events+ordinary,"me")
        assertSame(previous.index,updated.index)
        val extra=packet("family","first")
        val appended=updated.update(events+ordinary+extra,"me")
        assertEquals(listOf(family.id,extra.id),appended.index["family"]?.get("first"))
        assertSame(previous.index["aquarium"],appended.index["aquarium"])
        val removed=appended.update(listOf(aquarium),"me")
        assertNull(removed.index["family"])
        assertEquals(listOf(aquarium.id),removed.index["aquarium"]?.get("first"))
    }

    @Test fun groupedStatusFollowsLeastAdvancedItem() {
        val event=Event(chatId="peer",origin="me",text="first")
        val read=Message(event,event.text,false,false,true,true)
        val pending=read.copy(base=event.copy(id=newId()),delivered=false,read=false)
        val uploaded=setOf(pending.base.id)
        assertEquals("в очереди",slowestDelivery(sequenceOf(read,pending),"me",emptySet()))
        assertEquals(DeliveryStage.DIRECT_IN_TRANSIT,deliveryStage(pending,"me",emptySet(),uploaded))
        assertEquals(DeliveryStage.DISK_IN_TRANSIT,deliveryStage(pending,"me",emptySet(),emptySet(),uploaded))
        assertEquals(DeliveryStage.UPLOADED,deliveryStage(pending,"me",uploaded,uploaded))
        assertEquals(DeliveryStage.DELIVERED,deliveryStage(pending.copy(delivered=true),"me",emptySet(),uploaded))
        assertEquals("на Диске",slowestDelivery(sequenceOf(read,pending),"me",uploaded))
        assertEquals("доставлено",slowestDelivery(sequenceOf(read,pending.copy(delivered=true)),"me",uploaded))
        assertEquals("прочитано",slowestDelivery(sequenceOf(read),"me",emptySet()))
        assertFalse(VaultState().mergeMinuteMessages)
    }
    @Test fun attachmentPreviewUsesTypeAndCaption() {
        val file=Attachment("id","89e5-9121.mp4","video/mp4",100,"")
        assertEquals("Получено · Видео",chatPreview(file.name,file,incoming=true))
        assertEquals("Отправлено · Видео · Смотри",chatPreview("Смотри",file,incoming=false))
        assertEquals("Получено · GIF-анимация",chatPreview("",file.copy(mime="image/gif"),incoming=true))
        assertEquals("Видео",chatPreview(file.name,file))
        assertEquals("Видео · Смотри",chatPreview("Смотри",file))
        assertEquals("Видео",chatPreview("",file.copy(mime="application/octet-stream")))
        assertEquals("GIF-анимация",chatPreview("",file.copy(name="img.GIF",mime="image/gif")))
        assertEquals("Голосовое сообщение",chatPreview("",file.copy(mime="audio/x-submarine-voice")))
        assertEquals("Фото",chatPreview("",file.copy(mime="image/jpeg")))
        assertEquals("Аудио",chatPreview("",file.copy(mime="audio/ogg")))
        assertEquals("Документ",chatPreview("",file.copy(mime="application/pdf")))
        assertEquals("https://example.org",chatPreview("https://example.org",file.copy(mime=app.submarine.net.LINK_PREVIEW_MIME)))
    }
    @Test fun immediateReplyFollowsAlreadyReceivedMessage() {
        val incoming=Event(chatId="peer",origin="peer",text="first",timestamp=1001)
        val state=VaultState(events=listOf(incoming,incoming.copy(id=newId(),messageId=newId(),chatId="other",timestamp=6000)))
        val reply=Event(chatId="peer",origin="self",text="reply",timestamp=state.nextMessageTime("peer",1000))
        assertEquals(1002L,reply.timestamp)
        assertEquals(1002L,state.nextMessageTime("peer",incoming.timestamp))
        val stored=codec.decodeFromString(VaultState.serializer(),codec.encodeToString(VaultState.serializer(),state.copy(events=state.events+reply)))
        assertEquals(listOf(incoming.id,reply.id),chatTimeline(messages(stored,"peer","self"),emptyList(),"peer").map { it.key })
    }
    @Test fun delayedIncomingUsesSentTimeWithoutMarkingRead() {
        val sent = Event(chatId="peer",origin="self",text="queued",timestamp=5_000)
        val delayed = Event(chatId="peer",origin="peer",text="sent earlier",timestamp=1_000)
        val initial = VaultState(events=listOf(sent),outbox=listOf(sent.id))
        val legacy = initial.copy(events=initial.events+delayed)
        assertEquals(listOf(delayed.id,sent.id),messages(legacy,"peer","self").map { it.base.id })

        val arrived=initial.placeIncomingMessage(delayed,6_000).copy(events=legacy.events)
        val saved=codec.decodeFromString(VaultState.serializer(),codec.encodeToString(VaultState.serializer(),arrived))
        val pendingTimeline=chatTimeline(messages(saved,"peer","self"),emptyList(),"peer")
        assertEquals(listOf(delayed.id,sent.id),pendingTimeline.map { it.key })
        assertEquals(1_000L,pendingTimeline.first().timestamp)
        assertEquals(listOf(delayed.id),unreadMessages(saved,"peer","self").map { it.base.id })
        val acknowledged=saved.copy(outbox=emptyList(),delivered=setOf(sent.id))
        assertEquals(pendingTimeline.map { it.key },chatTimeline(messages(acknowledged,"peer","self"),emptyList(),"peer").map { it.key })
        val next=Event(chatId="peer",origin="self",timestamp=acknowledged.nextMessageTime("peer",6_000))
        val withReply=acknowledged.copy(events=acknowledged.events+next)
        assertEquals(listOf(delayed.id,sent.id,next.id),messages(withReply,"peer","self").map { it.base.id })
        val ordinary=pendingTimeline.last().messages.single()
        assertEquals(7_000L,ordinary.copy(base=ordinary.base.copy(timestamp=7_000)).timelineTime)
        val reordered=pendingTimeline.first().messages.single()
        assertEquals(1_000L,reordered.copy(delivered=true).timelineTime)
    }

    @Test fun delayedBurstCrossesRepliesAndCallsChronologically() {
        fun message(sender:String,time:Long)=Event(chatId="peer",origin=sender,timestamp=time)
        val own=message("self",10_000)
        val first=message("peer",1_000)
        val second=message("peer",2_000)
        val third=message("peer",3_000)
        val delayedAfterCall=message("peer",500)
        val call=CallLog(newId(),"peer",true,20_010,durationSeconds=0,result="test")
        var state=VaultState(events=listOf(own),callHistory=listOf(call))
        for((index,event) in listOf(third,first,second,delayedAfterCall).withIndex()) {
            val arrival=if(event==delayedAfterCall) 20_011L else 20_000L+index
            state=state.placeIncomingMessage(event,arrival).copy(events=state.events+event)
        }
        val timeline=chatTimeline(messages(state,"peer","self"),state.callHistory,"peer")
        val expected=listOf(delayedAfterCall.id,first.id,second.id,third.id,own.id,"call-${call.id}")
        assertEquals(expected,timeline.map { it.key })
        val legacy=state.copy(localTimelineTimes=mapOf(first.id to 20_001L,second.id to 20_002L,third.id to 20_000L))
        assertEquals(expected,chatTimeline(messages(legacy,"peer","self"),state.callHistory,"peer").map { it.key })
    }

    @Test fun equalTimesUseStableIdsAndFutureClocksStayBounded() {
        val a=Event(chatId="peer",origin="peer",timestamp=1000)
        val b=a.copy(id=newId(),messageId=newId())
        val future=Event(chatId="peer",origin="peer",timestamp=9999999)
        val state=VaultState(events=listOf(b,a,future)).placeIncomingMessage(future,2000)
        val rows=messages(state,"peer","self")
        assertEquals(listOf(a.id,b.id).sorted()+future.id,rows.map { it.base.id })
        assertEquals(2000L,rows.last().timelineTime)
    }

    @Test fun mixedRoutesKeepSenderOrderEvenAfterLongDeliveryDelay() {
        val first=Event(chatId="peer",origin="peer",timestamp=1000,text="first")
        val second=Event(chatId="peer",origin="peer",timestamp=2000,text="second")
        var state=VaultState(events=listOf(second))
        state=state.placeIncomingMessage(first,200_000).copy(events=state.events+first)
        assertEquals(listOf(first.id,second.id),messages(state,"peer","self").map { it.base.id })
    }
    @Test fun forwardedRunsAreSeparate() {
        val flags=listOf(false,false,true,true,true,false,false)
        assertArrayEquals(booleanArrayOf(false,true,false,true,true,false,true),
            minuteJoins(flags,{"sender"},{0L},forwarded={it}))
    }
    @Test fun narrowAndWideBubblesMakeSeparateRuns() {
        val rows=listOf(238,80,89,101,220,210,0,233)
        val ranges=minuteJoins(rows,author={"a"},time={200L},width={it}).minuteRanges()
        assertEquals(listOf(null,1..3,1..3,1..3,4..5,4..5,null,null),ranges.toList())
    }
    @org.junit.Test fun minuteStartsAtFirstMessageAndBreaksAtCallsOrAnotherAuthor() {
        val rows=listOf("a" to 20L,"a" to 59_999L,"a" to 60_000L,null to 60_021L,
            "a" to 60_022L,"b" to 60_023L,"b" to 60_024L,"a" to 60_025L)
        org.junit.Assert.assertArrayEquals(booleanArrayOf(false,true,false,false,false,false,true,false),
            minuteJoins(rows,{it.first},{it.second}))
    }
 @Test fun callsAppearBetweenMessagesAndExportDuration() {
  val a = Event(chatId = "peer",origin = "self",text = "before",timestamp = 1000)
  val b = Event(chatId = "peer",origin = "peer",text = "after",timestamp = 3000)
  val call = CallLog(newId(),"peer",false,2000,65,"Звонок завершён",true)
  val other = call.copy(id = newId(),peer = "other")
  val state = VaultState(events = listOf(a,b),callHistory = listOf(call,other))
  val timeline = chatTimeline(messages(state,"peer","self"),state.callHistory,"peer")
  assertEquals(listOf(a.id,"call-${call.id}",b.id),timeline.map { it.key })
  val export = exportHistory(state,"peer","self")
  assertTrue(export.indexOf("before") < export.indexOf("Исходящий звонок"))
  assertTrue(export.indexOf("Исходящий звонок") < export.indexOf("after"))
  assertTrue(export.contains("1:05"))
 }
 @Test fun failedCallAndSubsecondConversationAreDistinct() {
  val failed = CallLog(newId(),"peer",true,1000,0,"Пропущенный входящий вызов")
  assertTrue(callDescription(failed).contains("пропущен"))
  assertTrue(callDescription(failed.copy(connected = true)).endsWith("0:00"))
  assertEquals("1:01:01",callDuration(3661))
 }
 @Test fun olderCallRecordsRemainReadable() {
  val old = """{"id":"00000000-0000-0000-0000-000000000001","peer":"peer","incoming":true,"timestamp":1000,"durationSeconds":12,"result":"Звонок завершён"}"""
  assertTrue(codec.decodeFromString(CallLog.serializer(),old).connected)
 }
}
