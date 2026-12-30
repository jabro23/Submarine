package app.submarine

import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.content.Intent
import android.os.SystemClock
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.Identity
import app.submarine.ui.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RadiogramDeviceTest {
    @Test fun oldImplicitSpeedUsesTheNewDefaultAndExplicitChoicesAreKept() {
        val parent=InstrumentationRegistry.getInstrumentation().targetContext
        val name="radiogram-speed-test-${newId()}"
        val prefs=parent.getSharedPreferences(name,0)
        val context=object:android.content.ContextWrapper(parent) {
            override fun getSharedPreferences(name:String,mode:Int)=prefs
        }
        val original=updatedRadioOptions.value
        try {
            prefs.edit().putInt("speed",1).commit()
            prefs.edit().putString("style",RadioStyle.TERMINAL.name).commit()
            val defaults=radioOptions(context)
            assertEquals(RadioSpeed.FASTER,defaults.speed)
            assertEquals(RadioStyle.SONAR,defaults.style)
            saveRadioOptions(context,defaults.copy(volume=9))
            assertEquals(RadioSpeed.FASTER,radioOptions(context).speed)
            saveRadioOptions(context,defaults.copy(speed=RadioSpeed.NORMAL),saveSpeed=true)
            assertEquals(RadioSpeed.NORMAL,radioOptions(context).speed)
            saveRadioOptions(context,radioOptions(context).copy(style=RadioStyle.TERMINAL),saveStyle=true)
            assertEquals(RadioStyle.TERMINAL,radioOptions(context).style)
            saveRadioOptions(context,radioOptions(context).copy(glow=false))
            assertEquals(RadioSpeed.NORMAL,radioOptions(context).speed)
        } finally {
            updatedRadioOptions.value=original
            parent.deleteSharedPreferences(name)
        }
    }

    @Test fun restoredCardAppearsAtFullHeightOnFirstLayoutAndAfterReopening() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val id=newId()
        val text="Приём. Связь установлена. Радиограмма уже расшифрована."
        val key=radioKey("reopen-test",id,text)
        val track=MorseTimeline.encode(text)
        RadioHistory(context).use { it.write(key,RadioProgress(track.duration,text.length,complete=true)) }
        val window=ins.startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val shown=mutableStateOf(true)
        val mounted=AtomicBoolean(false)
        val heights=ConcurrentLinkedQueue<Int>()
        try {
            ins.runOnMainSync {
                window.setContent {
                    MaterialTheme {
                        if(shown.value) {
                            DisposableEffect(Unit) {
                                mounted.set(true)
                                onDispose { mounted.set(false) }
                            }
                            RadiogramCard("reopen-test",id,text,
                                modifier=Modifier.width(180.dp).onSizeChanged { heights.add(it.height) })
                        }
                    }
                }
            }
            fun assertOneHeight() {
                val until=SystemClock.elapsedRealtime()+5000
                while(heights.isEmpty() && SystemClock.elapsedRealtime()<until) Thread.sleep(25)
                Thread.sleep(500)
                val measured=heights.filter { it>0 }
                assertTrue(measured.isNotEmpty())
                assertEquals(1,measured.distinct().size)
            }
            assertOneHeight()
            val full=heights.first()
            ins.runOnMainSync { shown.value=false }
            val until=SystemClock.elapsedRealtime()+5000
            while(mounted.get() && SystemClock.elapsedRealtime()<until) Thread.sleep(25)
            assertFalse(mounted.get())
            heights.clear()
            ins.runOnMainSync { shown.value=true }
            assertOneHeight()
            assertEquals(full,heights.first())
        } finally {
            ins.runOnMainSync { window.finish() }
            RadioHistory(context).use { it.writableDatabase.delete("progress","id=?",arrayOf(key)) }
        }
    }

    @Test fun firstPlaybackExpandsTheRadiogramAndMessageBubbleTogether() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val id=newId()
        val text="EEEEEEEEEEEEEEEEEEEE"
        val track=MorseTimeline.encode(text)
        val key=radioKey("expand-test",id,text)
        val options=RadioOptions(speed=RadioSpeed.DOUBLE,noise=false,requireSound=false)
        val window=ins.startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val radioHeight=AtomicInteger(0)
        val sizes=ConcurrentLinkedQueue<Pair<Int,Int>>()
        try {
            ins.runOnMainSync {
                window.setContent {
                    MaterialTheme {
                        MessageBubbleContent(
                            modifier=Modifier.width(155.dp).onSizeChanged { sizes.add(radioHeight.get() to it.height) },
                            spacing=4.dp,timestamp="12:00",delivery=null,mode="",animateHeight=false
                        ) {
                            RadiogramCard("expand-test",id,text,preview=options,
                                modifier=Modifier.width(130.dp).onSizeChanged { radioHeight.set(it.height) })
                        }
                    }
                }
            }
            val until=SystemClock.elapsedRealtime()+5000
            while(sizes.isEmpty() && SystemClock.elapsedRealtime()<until) Thread.sleep(25)
            assertTrue(sizes.isNotEmpty())
            ins.runOnMainSync { RadiogramPlayer.toggle(context,key,track,options,save=false) }
            val deadline=SystemClock.elapsedRealtime()+9000
            var finished=false
            while(!finished && SystemClock.elapsedRealtime()<deadline) {
                ins.runOnMainSync { finished=RadiogramPlayer.state(key).complete }
                if(!finished) Thread.sleep(25)
            }
            assertTrue("Playback completed",finished)
            Thread.sleep(300)
            val measured=sizes.toList()
            val footerHeight=measured.first().let { (radio,bubble) -> bubble-radio }
            assertTrue("The bubble and radiogram resize together: ${measured.distinct()}",
                measured.all { (radio,bubble) -> radio>0 && bubble-radio==footerHeight })
            assertTrue("The card never collapses during the first playback: ${measured.distinct()}",
                measured.zipWithNext().all { (before,after) -> after.second>=before.second })
            assertTrue(measured.last().second-measured.first().second>40*context.resources.displayMetrics.density)
            if(android.animation.ValueAnimator.areAnimatorsEnabled()) assertTrue(measured.distinct().size>=4)
        } finally {
            ins.runOnMainSync { RadiogramPlayer.disposePreview(key); window.finish() }
        }
    }

    @Test fun firstPlaybackLiftsHistoryWhileKeepingTheBottomOfTheCardAnchored() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val id=newId()
        val text="EEEEEEEEEEEEEEEEEEEE"
        val key=radioKey("scroll-test",id,text)
        val options=RadioOptions(speed=RadioSpeed.DOUBLE,noise=false,requireSound=false)
        val window=ins.startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val bounds=ConcurrentLinkedQueue<Pair<Int,Int>>()
        val started=AtomicBoolean(false)
        val settled=AtomicBoolean(false)
        fun playButton(node:android.view.accessibility.AccessibilityNodeInfo?):android.view.accessibility.AccessibilityNodeInfo? {
            if(node==null) return null
            if(node.contentDescription?.toString()=="Воспроизвести" && node.isVisibleToUser) {
                return generateSequence(node) { it.parent }.firstOrNull { it.isClickable }
            }
            return (0 until node.childCount).firstNotNullOfOrNull { playButton(node.getChild(it)) }
        }
        try {
            ins.runOnMainSync {
                window.setContent {
                    MaterialTheme {
                        val history=rememberLazyListState(initialFirstVisibleItemIndex=2)
                        val anchor=remember { RadioScrollAnchor() }
                        LazyColumn(Modifier.width(180.dp).height(330.dp).anchorRadio(history,anchor),state=history) {
                            item { Spacer(Modifier.height(460.dp)) }
                            item {
                                RadiogramCard("scroll-test",id,text,preview=options,
                                    modifier=Modifier.width(130.dp).onGloballyPositioned {
                                        bounds.add(it.positionInRoot().y.roundToInt() to it.size.height)
                                    },onFirstPlayback={ started.set(true) },
                                    anchor=anchor,
                                    onTranscriptSettled={ if(started.get()) { anchor.stop(); settled.set(true) } })
                            }
                            item { Spacer(Modifier.height(8.dp)) }
                        }
                    }
                }
            }
            val readyBy=SystemClock.elapsedRealtime()+5000
            var play=playButton(ins.uiAutomation.rootInActiveWindow)
            while((play==null || bounds.isEmpty()) && SystemClock.elapsedRealtime()<readyBy) {
                Thread.sleep(25)
                play=playButton(ins.uiAutomation.rootInActiveWindow)
            }
            val initial=requireNotNull(bounds.lastOrNull())
            assertTrue(requireNotNull(play).performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
            val completedBy=SystemClock.elapsedRealtime()+5000
            while(!settled.get() && SystemClock.elapsedRealtime()<completedBy) Thread.sleep(25)
            assertTrue("The Play button started and settled the expansion",settled.get())
            ins.waitForIdleSync()
            val frames=(listOf(initial)+bounds.toList().dropWhile { it==initial }).distinct()
            val (finalTop,finalHeight)=frames.last()
            val growth=finalHeight-initial.second
            assertTrue("The transcript expanded: $frames",growth>30*context.resources.displayMetrics.density)
            assertTrue("History moved upward smoothly: $frames",
                frames.zipWithNext().all { (before,after) -> after.first<=before.first+1 })
            assertTrue("The bottom stayed anchored: $frames",
                abs(finalTop+finalHeight-initial.first-initial.second)<=2*context.resources.displayMetrics.density)
            if(android.animation.ValueAnimator.areAnimatorsEnabled()) assertTrue("Movement spans several frames: $frames",
                frames.map { it.first }.distinct().size>=4)
        } finally {
            ins.runOnMainSync { RadiogramPlayer.disposePreview(key); window.finish() }
        }
    }

    @Test fun blinkingCursorDoesNotChangeTheHeightOfWrappedText() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val window=ins.startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val decoded=mutableStateOf(AnnotatedString("ПРИЁМ"))
        val cursor=mutableStateOf(false)
        val revealed=mutableStateOf(decoded.value.length)
        val height=AtomicInteger(0)
        fun awaitHeight(predicate:(Int)->Boolean):Int {
            val deadline=SystemClock.elapsedRealtime()+5000
            while(SystemClock.elapsedRealtime()<deadline) {
                val value=height.get()
                if(predicate(value)) return value
                Thread.sleep(25)
            }
            throw AssertionError("Unexpected transcript height: ${height.get()}")
        }
        try {
            ins.runOnMainSync {
                window.setContent {
                    MaterialTheme {
                        RadiogramTranscript(decoded.value,cursor.value,Color.White,Color.Green,true,
                            Modifier.width(110.dp).onSizeChanged { height.set(it.height) },revealedLength=revealed.value)
                    }
                }
            }
            val singleLine=awaitHeight { it>0 }
            ins.runOnMainSync { decoded.value=AnnotatedString("ПРИЁМ. СВЯЗЬ УСТАНОВЛЕНА") }
            val wrapped=awaitHeight { it>singleLine }
            val offsets=listOf(0,1,6,decoded.value.length/2,decoded.value.length)
            for((frame,offset) in offsets.withIndex()) {
                ins.runOnMainSync {
                    revealed.value=offset
                    cursor.value=frame%2==0
                }
                ins.waitForIdleSync()
                Thread.sleep(100)
                assertEquals(wrapped,height.get())
            }
        } finally { ins.runOnMainSync { window.finish() } }
    }

    @Test fun replayKeepsDecodedTextAndAudioFocusLossPausesAtTheCurrentPosition() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val window=ins.startActivitySync(Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val key="radio-playback-test-${newId()}"
        val track=MorseTimeline.encode("SOS ✨")
        val manager=context.getSystemService(AudioManager::class.java)
        val interruption=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build())
            .setOnAudioFocusChangeListener { }.build()
        fun await(predicate:(RadioProgress)->Boolean):RadioProgress {
            val until=SystemClock.elapsedRealtime()+7_000
            var value=RadioProgress()
            while(SystemClock.elapsedRealtime()<until) {
                ins.runOnMainSync { value=RadiogramPlayer.state(key) }
                if(predicate(value)) return value
                Thread.sleep(25)
            }
            throw AssertionError("Unexpected playback state: $value")
        }
        try {
            ins.runOnMainSync { RadiogramPlayer.toggle(context,key,track,RadioOptions(speed=RadioSpeed.FASTER,requireSound=false),save=false) }
            await { it.complete && !it.playing }
            ins.runOnMainSync { RadiogramPlayer.toggle(context,key,track,RadioOptions(speed=RadioSpeed.FASTER,requireSound=false),save=false) }
            val replay=await { it.playing && it.position in 100..(track.duration/2) }
            assertEquals(track.text.length,replay.revealed)
            assertEquals(RadioSpeed.FASTER,replay.playbackSpeed)
            assertNull(replay.speed)
            ins.runOnMainSync { assertEquals(AudioManager.AUDIOFOCUS_REQUEST_GRANTED,manager.requestAudioFocus(interruption)) }
            val paused=await { !it.playing && it.position>=replay.position }
            assertTrue(paused.position<track.duration)
            assertTrue(paused.complete)
            assertNull(paused.playbackSpeed)
            assertNull(paused.speed)
        } finally {
            ins.runOnMainSync {
                manager.abandonAudioFocusRequest(interruption)
                RadiogramPlayer.disposePreview(key)
                window.finish()
            }
        }
    }

    @Test fun proceduralAudioSupportsPauseSeekAndSpeedOnAndroid() {
        val timeline=MorseTimeline.encode("Приём. Связь установлена")
        val source=RadioWave(timeline,RadioOptions())
        val player=MediaPlayer()
        try {
            player.setDataSource(source)
            player.prepare()
            assertEquals((timeline.duration+120).toDouble(),player.duration.toDouble(),35.0)
            player.start()
            val until=SystemClock.elapsedRealtime()+3000
            while(player.currentPosition<160 && SystemClock.elapsedRealtime()<until) Thread.sleep(25)
            player.pause()
            val pausedAt=player.currentPosition
            assertTrue(pausedAt>=160)
            Thread.sleep(110)
            assertEquals(pausedAt.toDouble(),player.currentPosition.toDouble(),45.0)
            player.playbackParams=PlaybackParams().allowDefaults().setSpeed(RadioSpeed.FASTER.rate).setPitch(1f)
            player.start()
            Thread.sleep(230)
            assertTrue(player.currentPosition>=pausedAt+200)
            assertEquals(1.5f,player.playbackParams.speed,0.01f)
            player.playbackParams=PlaybackParams().allowDefaults().setSpeed(RadioSpeed.DOUBLE.rate).setPitch(1f)
            assertEquals(2f,player.playbackParams.speed,0.01f)
            assertEquals(1f,player.playbackParams.pitch,0.01f)
        } finally { player.release() }
    }

    @Test fun soundBeginsAndEndsAtZeroWithBakedAmbience() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        assertTrue(RadioOptions().requireSound)
        assertTrue(RadioOptions().noise)
        assertEquals(RadioStyle.SONAR,RadioOptions().style)
        assertEquals(RadioSpeed.FASTER,RadioOptions().speed)
        val ambience=RadioAmbience.load(context)
        assertEquals(ambience.sample(0),ambience.sample(ambience.period),0.0)
        val track=MorseTimeline.encode("👩‍🚀")
        val wave=RadioWave(track,RadioOptions(),ambience)
        val pcm=ByteArray((wave.getSize()-44).toInt())
        assertEquals(pcm.size,wave.readAt(44,pcm,0,pcm.size))
        assertArrayEquals(byteArrayOf(0,0),pcm.copyOfRange(0,2))
        assertArrayEquals(byteArrayOf(0,0),pcm.copyOfRange(pcm.size-2,pcm.size))
        val samples=ShortArray(pcm.size/2)
        ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        assertTrue(samples.maxOf { abs(it.toInt()) }>=256)
        val silent=RadioWave(track,RadioOptions(noise=false),ambience)
        silent.readAt(44,pcm,0,pcm.size)
        assertTrue(pcm.all { it==0.toByte() })

        val finalDot=MorseTimeline.encode("Е")
        val dryWave=RadioWave(finalDot,RadioOptions(noise=false))
        val dryPcm=ByteArray((dryWave.getSize()-44).toInt())
        assertEquals(dryPcm.size,dryWave.readAt(44,dryPcm,0,dryPcm.size))
        val audio=ByteBuffer.wrap(dryPcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val signalEnd=finalDot.duration*16
        assertTrue("The final dot retains its level before its own release",
            (signalEnd-15*16 until signalEnd-10*16).maxOf { abs(audio[it].toInt()) }>8000)
        assertTrue("Completion fade has a separate sound tail",dryPcm.size/2-signalEnd>=100*16)
        assertTrue((signalEnd until audio.limit()).all { audio[it].toInt()==0 })
    }

    @Test fun decodingPositionSurvivesReopeningLocalDatabase() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val key="radio-device-test-${newId()}"
        val expected=RadioProgress(position=420,revealed=7,complete=true)
        RadioHistory(context).use { it.write(key,expected) }
        RadioHistory(context).use {
            assertEquals(expected,it.read(key))
            it.writableDatabase.delete("progress","id=?",arrayOf(key))
        }
    }

    @Test fun directAndGroupMessagesKeepTheSameVersionedTextAfterDelivery() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"radiogram-").toFile()
        val aliases=mutableListOf<String>()
        suspend fun client(name:String):Repository {
            val dir=File(root,name).apply { mkdir() }
            val alias="radio-test-${newId()}".also(aliases::add)
            return Repository(object:android.content.ContextWrapper(context) {
                override fun getFilesDir()=dir
                override fun getDatabasePath(name:String)=File(dir,name)
            },Identity(alias)).also { it.load(); it.finishProfile(name,"",null) }
        }
        suspend fun deliver(from:Repository,to:Repository,event:Event) {
            assertEquals(event.id,to.receive(from.identity.id,Packet(name=from.state.value.name,status="",event=event)).acknowledgment)
        }
        try {
            val admin=client("Admin")
            val guest=client("Guest")
            admin.addPeer(Invitation(fingerprint=guest.identity.id,name="Guest",hosts=listOf("localhost")),"localhost")
            guest.addPeer(Invitation(fingerprint=admin.identity.id,name="Admin",hosts=listOf("localhost")),"localhost")
            val text="Приём. A1 👩‍🚀"
            admin.send(guest.identity.id,text,radiogram=true)
            val direct=admin.state.value.events.last()
            deliver(admin,guest,direct)
            assertEquals(text,radiogramText(messages(guest.state.value,admin.identity.id,guest.identity.id).last().text))
            assertNull(direct.attachment)

            admin.createGroup("Radio",setOf(guest.identity.id))
            val group=admin.state.value.groups.single().id
            deliver(admin,guest,admin.state.value.events.last { it.isGroupWire("invite") })
            guest.groupAction(group,"join")
            deliver(guest,admin,guest.state.value.events.last { it.isGroupWire("join") })
            deliver(admin,guest,admin.state.value.events.last { it.isGroupWire("roster") })
            admin.sendGroup(group,text,emptyList(),radiogram=true)
            deliver(admin,guest,admin.state.value.events.last { it.isGroupWire("line") })
            val line=guest.state.value.groups.single().lines.last()
            assertEquals(text,radiogramText(line.asMessage(guest.state.value.groups.single()).text))
            assertNull(line.attachment)
        } finally {
            root.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); aliases.forEach(::deleteEntry) }
        }
    }
}
