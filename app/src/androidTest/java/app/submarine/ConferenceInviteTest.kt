package app.submarine

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.*
import java.io.File
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.webrtc.*

class ConferenceInviteTest {
    @Test fun answeringPhoneRingsItsOwnContactAndCompletesMesh() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(app.cacheDir,"conference-"+newId()).apply { mkdirs() }
        val ids=listOf("a".repeat(64),"b".repeat(64),"c".repeat(64))
        val repos=ids.indices.map { n ->
            val dir=File(root,n.toString()).apply { mkdirs() }
            Repository(object:ContextWrapper(app) { override fun getFilesDir()=dir }).also { it.load() }
        }
        suspend fun add(owner:Int,peer:Int) {
            repos[owner].addPeer(Invitation(fingerprint=ids[peer],name="Peer "+peer,hosts=listOf("127.0.0.1")),"127.0.0.1")
        }
        add(0,1); add(1,0); add(1,2); add(2,1)
        assertFalse(repos[0].state.value.peers.any { it.id==ids[2] })
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(app).createInitializationOptions())
        val factory=PeerConnectionFactory.builder().createPeerConnectionFactory()
        val source=factory.createAudioSource(MediaConstraints())
        val tracks=ids.indices.map { factory.createAudioTrack("silent"+it,source).apply {setEnabled(false)} }
        val scope=CoroutineScope(Dispatchers.Main+SupervisorJob())
        val rooms=mutableMapOf<Int,CallRoom>()
        val opened=List(3){CompletableDeferred<Unit>()}
        val members=mutableMapOf<Int,String>()
        val lastPeerLeft=CompletableDeferred<Unit>()
        val promotedHello=CompletableDeferred<Unit>()
        val survivors=mutableListOf<ConferenceLeg>()
        val errors=mutableListOf<String>()
        val pendingIce=mutableListOf<CallSignal>()
        var incoming:ConferenceLeg?=null
        var offers=0
        val activeId=newId()
        fun config()=PeerConnection.RTCConfiguration(emptyList()).apply { sdpSemantics=PeerConnection.SdpSemantics.UNIFIED_PLAN }
        fun room(n:Int,partner:Int,callId:String):CallRoom {
            val call=CallState(callId,ids[partner],CallPhase.ACTIVE,incoming=n!=0)
            return CallRoom(call,repos[n],scope,{peer,id,send,fail,open,msg ->
                ConferenceLeg(peer,id,scope,factory,config(),tracks[n],send,fail,{
                    opened[n].complete(Unit); open()
                },msg)
            },{ message ->
                if(n==2) incoming!!.control.send(message)
                else { scope.launch { rooms.getValue(partner).fromPrimary(message) }; true }
            },{ peer,s ->
                check(n==1 && peer==ids[2])
                scope.launch {
                    if(s.kind==CallSignalKind.OFFER) {
                        check(s.conference); offers++
                        rooms[2]=room(2,1,s.callId)
                        incoming=ConferenceLeg(ids[1],s.callId,scope,factory,config(),tracks[2],
                            { answer-> rooms.getValue(1).receiveDisk(ids[2],answer) },
                            {errors.add("incoming connection failed")},
                            {incoming!!.control.send(JSONObject().put("t","hello"))},
                            {rooms.getValue(2).fromPrimary(it)})
                        incoming!!.receive(s); pendingIce.forEach { incoming!!.receive(it) }
                    } else if(s.kind==CallSignalKind.ICE) incoming?.receive(s) ?: pendingIce.add(s)
                }
                true
            },{ member,_ -> if(member!=null) members[n]=member.id },errors::add,
                lastPeerLeft={ if(n==2) lastPeerLeft.complete(Unit) })
        }
        try {
            withContext(Dispatchers.Main) {
                rooms[0]=room(0,1,activeId); rooms[1]=room(1,0,activeId)
                rooms.getValue(1).invite(ids[2])
            }
            withTimeout(15000) { opened.forEach {it.await()} }
            withContext(Dispatchers.Main) {
                assertEquals(1,offers); assertEquals(mapOf(0 to ids[2],1 to ids[2],2 to ids[0]),members)
                assertTrue(errors.toString(),errors.isEmpty())
                // The host (phone 1) leaves. Phones 0 and 2 have an independent audio leg.
                assertEquals(ids[2],rooms.getValue(0).continueWithoutPrimary()?.id)
                assertEquals(ids[0],rooms.getValue(2).continueWithoutPrimary()?.id)
                rooms.getValue(1).notifyDeparture()
                rooms.getValue(1).close()
                assertTrue(rooms.getValue(0).canContinue)
                assertTrue(rooms.getValue(2).canContinue)
                val left=checkNotNull(rooms.getValue(0).promoteSurvivor()).also(survivors::add)
                val right=checkNotNull(rooms.getValue(2).promoteSurvivor()).also(survivors::add)
                assertFalse(rooms.getValue(0).canContinue)
                assertFalse(rooms.getValue(2).canContinue)
                right.control.received={ message ->
                    when(message.optString("t")) {
                        "hello" -> promotedHello.complete(Unit)
                        "depart" -> lastPeerLeft.complete(Unit)
                    }
                }
                assertTrue(left.control.send(JSONObject().put("t","hello")))
            }
            withTimeout(5000) { promotedHello.await() }
            withContext(Dispatchers.Main) {
                assertTrue(survivors.first().control.send(JSONObject().put("t","depart")))
            }
            withTimeout(5000) { lastPeerLeft.await() }
        } finally {
            withContext(Dispatchers.Main) {scope.cancel(); rooms.values.forEach {it.close()}; survivors.forEach {it.close()}; incoming?.close()}
            tracks.forEach { it.dispose() }; source.dispose(); factory.dispose()
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile); root.deleteRecursively()
        }
    }
}
