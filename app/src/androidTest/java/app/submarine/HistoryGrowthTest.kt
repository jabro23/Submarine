package app.submarine

import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.*
import app.submarine.ui.PreparedChatHistory
import app.submarine.ui.RecentChatHistories
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Opt in with -e historyCount N -e historyChats C -e historyPhase seed|measure|verify.
 * Run each phase in a separate instrumentation process, in the isolated audit package only.
 */
@RunWith(AndroidJUnit4::class)
class HistoryGrowthTest {
    @Test fun benchmark() = runBlocking {
        val args=InstrumentationRegistry.getArguments()
        val driver=InstrumentationRegistry.getInstrumentation()
        val app=driver.targetContext
        assumeTrue(app.packageName=="app.submarine.audit1497" && args.containsKey("historyCount"))
        val n=args.getString("historyCount")!!.toInt()
        val chats=args.getString("historyChats")!!.toInt()
        val phase=args.getString("historyPhase")!!
        require(n in 1000..300000 && chats in 1..100 && n%(2*chats)==0)
        val root=File(app.filesDir,"synthetic-growth-$n-$chats")
        val context=object:ContextWrapper(app) {
            override fun getFilesDir()=root
            override fun getDatabasePath(name:String)=File(root,name)
        }
        val rt=Runtime.getRuntime()
        fun heap()=(rt.totalMemory()-rt.freeMemory())/1024
        fun report(value:String) {
            driver.sendStatus(2,Bundle().apply {
                putString("stream","\nGROWTH n=$n chats=$chats phase=$phase heapKiB=${heap()} $value\n")
            })
        }
        fun time()=SystemClock.elapsedRealtimeNanos()
        fun elapsed(start:Long)=(time()-start)/1000000
        fun collect() { System.gc(); System.runFinalization(); System.gc(); Thread.sleep(100) }
        val db=File(root,"history.sqlite")
        fun integrity() {
            SQLiteDatabase.openDatabase(db.path,null,SQLiteDatabase.OPEN_READONLY).use { sql ->
                sql.rawQuery("PRAGMA quick_check",null).use { c -> assertTrue(c.moveToFirst()); assertEquals("ok",c.getString(0)) }
            }
        }
        val peers=List(chats) { Peer((it+1).toString(16).padStart(64,'0'),"Person $it","127.0.0.1") }
        val first=peers.first().id
        fun id(i:Int)=UUID(0x1000000000004000L,Long.MIN_VALUE+i).toString()
        report("begin maxKiB=${rt.maxMemory()/1024}")
        if(phase=="seed") {
            check(root.mkdirs())
            val repo=Repository(context)
            val self=repo.identity.id
            val seen=hashSetOf<String>()
            val delivered=hashSetOf<String>()
            val events=List(n) { i ->
                val peer=peers[i%chats].id
                val incoming=(i/chats)%2==0
                val key=id(i)
                if(incoming) seen.add(key) else delivered.add(key)
                Event(id=key,messageId=id(i+n),chatId=peer,origin=if(incoming) peer else self,
                    text="Сообщение $i. Проверка сохранения переписки после перезапуска приложения.",
                    timestamp=1700000000000L+i*1000L)
            }
            val state=VaultState(peers=peers,events=events,seen=seen,delivered=delivered)
            val start=time()
            HistoryStore(context,EncryptedFiles(context)).save(state)
            report("saveMs=${elapsed(start)} diskKiB=${db.length()/1024}")
            integrity()
        } else {
            check(db.exists())
            collect()
            report("loading")
            val start=time()
            val repo=Repository(context)
            repo.load()
            val load=elapsed(start)
            assertTrue(repo.failure.value.orEmpty(),repo.ready.value)
            val state=repo.state.value
            assertEquals(if(phase=="verify") n+6 else n,state.events.size)
            assertEquals(n/2,state.seen.size)
            assertEquals(n/2,state.delivered.size)
            for(i in 0 until n) check(state.events[i].id==id(i) && state.events[i].messageId==id(i+n))
            collect()
            report("loadMs=$load count=${state.events.size} diskKiB=${db.length()/1024}")
            if(phase=="verify") {
                assertEquals(5,state.outbox.size)
                assertEquals("incoming",state.events.last().text)
                assertEquals(1,state.events.count { it.id==id(2*n) })
                integrity()
                report("quick_check=ok")
            } else {
                require(phase=="measure")
                val times=List(5) { i ->
                    val before=time()
                    repo.send(first,"outgoing $i")
                    elapsed(before)
                }
                report("sendMs=$times medianMs=${times.sorted()[2]}")
                val event=Event(id=id(2*n),chatId=first,origin=first,text="incoming")
                val packet=Packet(name="Peer",status="",event=event)
                val before=time()
                assertEquals(IncomingEventResult.Applied(event.id),repo.receive(first,packet))
                val receive=elapsed(before)
                val dup=time()
                assertEquals(IncomingEventResult.Duplicate(event.id),repo.receive(first,packet))
                report("receiveMs=$receive duplicateMs=${elapsed(dup)}")
                val latest=repo.state.value
                val indexStart=time()
                val byChat=RecentChatHistories().eventsByChat(latest.events)
                report("indexMs=${elapsed(indexStart)}")
                val open=time()
                val rows=messages(latest,first,repo.identity.id,byChat.getValue(first))
                report("messagesMs=${elapsed(open)} rows=${rows.size}")
                val timelineStart=time()
                val history=PreparedChatHistory(rows,chatTimeline(rows,latest.callHistory,first))
                assertEquals(n/chats+6,history.messageIds.size)
                assertEquals("incoming",rows.last().base.text)
                report("timelineAndIdsMs=${elapsed(timelineStart)} totalOpenMs=${elapsed(open)}")
            }
        }
        Unit
    }
}
