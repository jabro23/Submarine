package app.submarine.core
import org.junit.Assert.*
import org.junit.Test
class ChatTimelineTest {
    @Test fun forwardedRunsAreSeparateAndStillRespectWidth() {
        val flags=listOf(false,false,true,true,true,false,false)
        val widths=listOf(100,100,100,100,200,200,200)
        assertArrayEquals(booleanArrayOf(false,true,false,true,false,false,true),
            minuteJoins(flags.indices.toList(),{"sender"},{0L},{widths[it]},{flags[it]}))
    }
    @org.junit.Test fun widthOutlierStartsAnotherRun() {
        val widths=listOf(100,115,210,200,80)
        org.junit.Assert.assertArrayEquals(booleanArrayOf(false,true,false,true,false),
            minuteJoins(widths,{"a"},{100L},{it}))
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
  assertTrue(callDescription(failed).contains("Пропущенный"))
  assertTrue(callDescription(failed.copy(connected = true)).endsWith("0:00"))
  assertEquals("1:01:01",callDuration(3661))
 }
 @Test fun olderCallRecordsRemainReadable() {
  val old = """{"id":"00000000-0000-0000-0000-000000000001","peer":"peer","incoming":true,"timestamp":1000,"durationSeconds":12,"result":"Звонок завершён"}"""
  assertTrue(codec.decodeFromString(CallLog.serializer(),old).connected)
 }
}
