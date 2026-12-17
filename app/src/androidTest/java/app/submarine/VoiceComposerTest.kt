package app.submarine

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.Attachment
import app.submarine.ui.videoCircleBubbles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class VoiceComposerTest {
    @Test fun bubblesAreVisibleOutsideTheVideoCircle() {
        org.junit.Assume.assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        val bounds=java.util.concurrent.atomic.AtomicReference<androidx.compose.ui.geometry.Rect>()
        val visits=mutableSetOf<String>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme(colorScheme=androidx.compose.material3.darkColorScheme()) {
                    Box(Modifier.fillMaxSize().background(Color.Black),contentAlignment=Alignment.Center) {
                        Box(Modifier.size(176.dp).onGloballyPositioned { bounds.set(it.boundsInWindow()) }
                            .videoCircleBubbles(enabled=true,id="fixture",visits=visits)) {
                            Box(Modifier.fillMaxSize().clip(CircleShape).background(Color.Red))
                        }
                    }
                }
            } }
            repeat(20) {
                SystemClock.sleep(100)
                val area=bounds.get() ?: return@repeat
                val frame=automation.takeScreenshot()
                try {
                    val outerRadius=area.width/2f+3f
                    for(y in area.top.toInt() until area.center.y.toInt()) {
                        for(x in area.left.toInt() until area.right.toInt()) {
                            val dx=x-area.center.x
                            val dy=y-area.center.y
                            if(dx*dx+dy*dy>outerRadius*outerRadius && android.graphics.Color.green(frame.getPixel(x,y))>55) {
                                return
                            }
                        }
                    }
                } finally { frame.recycle() }
            }
            error("Expected a visible bubble above the porthole")
        }
    }

    @Test fun swipeSelectsVideoAndHoldingRecordsAnAttachment() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        org.junit.Assume.assumeTrue(context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_CAMERA_ANY))
        for(permission in listOf(android.Manifest.permission.CAMERA,android.Manifest.permission.RECORD_AUDIO)) {
            org.junit.Assume.assumeTrue(context.checkSelfPermission(permission)==android.content.pm.PackageManager.PERMISSION_GRANTED)
        }
        val automation=ins.uiAutomation
        val directory=java.io.File(context.cacheDir,"video-circle-test-"+java.util.UUID.randomUUID()).apply { mkdirs() }
        val repository=app.submarine.data.Repository(object:android.content.ContextWrapper(context) {
            override fun getFilesDir()=directory
        })
        kotlinx.coroutines.runBlocking { repository.load() }
        val attachment=java.util.concurrent.atomic.AtomicReference<Attachment>()
        val enabled=mutableStateOf(true)
        fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
            if(node==null || node.contentDescription?.toString()?.split(',')?.any { it.trim()==label }==true) return node
            return (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it),label) }
        }
        fun button(label:String):Rect {
            repeat(60) {
                if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
                find(automation.rootInActiveWindow,label)?.let { return Rect().also(it::getBoundsInScreen) }
                SystemClock.sleep(80)
            }
            error("Button not found: $label")
        }
        fun gesture(rect:Rect,vertical:Float,holdMillis:Long,onHold:(()->Unit)?=null) {
            val down=SystemClock.uptimeMillis()
            fun event(action:Int,y:Float) {
                val input=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,rect.exactCenterX(),y,0)
                input.source=InputDevice.SOURCE_TOUCHSCREEN
                try { assertTrue(automation.injectInputEvent(input,true)) } finally { input.recycle() }
            }
            event(MotionEvent.ACTION_DOWN,rect.exactCenterY())
            if(vertical!=0f) {
                for(step in 1..5) {
                    SystemClock.sleep(20)
                    event(MotionEvent.ACTION_MOVE,rect.exactCenterY()+vertical*step/5f)
                }
            } else {
                SystemClock.sleep(holdMillis)
                onHold?.invoke()
            }
            event(MotionEvent.ACTION_UP,rect.exactCenterY()+vertical)
        }
        val voice=context.getString(R.string.ui_voice_message)
        val video=context.getString(R.string.ui_video_message)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        app.submarine.ui.HeldCircleHost {
                        Box(androidx.compose.ui.Modifier.fillMaxSize(),contentAlignment=androidx.compose.ui.Alignment.Center) {
                            app.submarine.ui.VoiceRecordButton(repository,true,enabled.value,false,{error("Swiping sent a message")},
                                {error("A video circle entered the attachment draft")},androidx.compose.ui.unit.Dp(0f),
                                androidx.compose.ui.unit.Dp(56f),sendCircle={
                                    repository.send(repository.identity.id,"",attachment=it)
                                    attachment.set(it)
                                },onRecording={})
                        }
                        }
                    }
                } }
                val voiceButton=button(voice)
                gesture(voiceButton,-voiceButton.height().toFloat()*1.7f,0)
                val videoButton=button(video)
                SystemClock.sleep(1400)
                gesture(videoButton,0f,850)
                val stop=button("Завершить видеозапись")
                SystemClock.sleep(1600)
                gesture(button("Подсветка экрана"),0f,0)
                SystemClock.sleep(350)
                gesture(button("Сменить камеру"),0f,0)
                SystemClock.sleep(1400)
                val torch=button("Вспышка")
                gesture(torch,0f,0)
                SystemClock.sleep(350)
                gesture(torch,0f,0)
                gesture(stop,0f,0)
                gesture(button("Отправить видеокружок"),0f,0)
                fun awaitAttachment():Attachment {
                    val deadline=SystemClock.elapsedRealtime()+5000
                    while(attachment.get()==null && SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(100)
                    return requireNotNull(attachment.get()) { "Video recording did not produce an attachment" }
                }
                val file=awaitAttachment()
                assertEquals(file,app.submarine.core.messages(repository.state.value,repository.identity.id,
                    repository.identity.id).last().base.attachment)
                assertEquals(app.submarine.core.VIDEO_CIRCLE_MIME,file.mime)
                val bytes=kotlinx.coroutines.runBlocking { repository.attachmentBytes(repository.identity.id,file) }
                android.media.MediaMetadataRetriever().use {
                    it.setDataSource(app.submarine.data.AudioBytes(bytes))
                    assertTrue(it.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()>250)
                    assertEquals("yes",it.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO))
                    assertEquals("yes",it.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))
                    assertEquals(it.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH),
                        it.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT))
                }
                val extractor=android.media.MediaExtractor()
                try {
                    extractor.setDataSource(app.submarine.data.AudioBytes(bytes))
                    val audio=(0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
                        .single { it.getString(android.media.MediaFormat.KEY_MIME)?.startsWith("audio/")==true }
                    assertEquals(48_000,audio.getInteger(android.media.MediaFormat.KEY_SAMPLE_RATE))
                } finally { extractor.release() }
                attachment.set(null)
                kotlinx.coroutines.runBlocking { repository.holdVideoCircle(true) }
                SystemClock.sleep(300)
                val heldButton=button(video)
                gesture(heldButton,0f,2800) {
                    val marker=button("Отпустите для отправки видеокружка")
                    assertTrue(kotlin.math.abs(heldButton.exactCenterX()-marker.exactCenterX())<2f)
                    assertTrue(kotlin.math.abs(heldButton.exactCenterY()-marker.exactCenterY())<2f)
                }
                assertEquals(app.submarine.core.VIDEO_CIRCLE_MIME,awaitAttachment().mime)
                scenario.onActivity { enabled.value=false }
                val singleMode=button(voice)
                gesture(singleMode,-singleMode.height().toFloat()*1.7f,0)
                button(voice)
                val opened=mutableStateOf(false)
                val event=app.submarine.core.Event(chatId=repository.identity.id,origin=repository.identity.id,attachment=file)
                val message=app.submarine.core.Message(event,"",false,false,true,false)
                val bubbleVisits=mutableSetOf<String>()
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        Box(androidx.compose.ui.Modifier.fillMaxSize(),contentAlignment=androidx.compose.ui.Alignment.Center) {
                            app.submarine.ui.VideoCircleThumbnail(repository,event.origin,file,androidx.compose.ui.Modifier,
                                visible=true,onLongPress=null,open={ opened.value=true },messageId=event.id,bubbleVisits=bubbleVisits)
                            if(opened.value) app.submarine.ui.VideoAttachmentPlayer(repository,message,
                                close={opened.value=false},save={},external={})
                        }
                    }
                } }
                val thumbnail=button("Видеокружок")
                if(android.animation.ValueAnimator.areAnimatorsEnabled()) {
                    scenario.onActivity { assertTrue(event.id in bubbleVisits) }
                }
                assertTrue(!opened.value)
                gesture(thumbnail,0f,0)
                button("Закрыть видеокружок")
                SystemClock.sleep(350)
                val playing=button("Пауза")
                val close=button("Закрыть видеокружок")
                val distance=kotlin.math.hypot((playing.exactCenterX()-close.exactCenterX()).toDouble(),
                    (playing.exactCenterY()-close.exactCenterY()).toDouble())
                assertTrue("The close control should sit outside the porthole",
                    distance>=playing.width()/2.0+close.width()/2.0-2.0)
                gesture(playing,0f,0)
                button("Перемотка видеокружка")
                val paused=button("Воспроизвести видеокружок")
                gesture(paused,0f,0)
                button("Пауза")
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun waveformTracksLoudnessOverTime() = kotlinx.coroutines.runBlocking {
        val rate=44100
        val buffer=java.nio.ByteBuffer.allocate(44+rate*2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buffer.put("RIFF".toByteArray()).putInt(36+rate*2).put("WAVEfmt ".toByteArray()).putInt(16)
        buffer.putShort(1).putShort(1).putInt(rate).putInt(rate*2).putShort(2).putShort(16)
        buffer.put("data".toByteArray()).putInt(rate*2)
        for(i in 0 until rate) {
            val amplitude=if(i<rate/2) 1200 else 16000
            buffer.putShort((amplitude*kotlin.math.sin(2*Math.PI*440.0*i/rate)).toInt().toShort())
        }
        val waveform=app.submarine.data.VoiceWaveform.load("synthetic-test-tone") {buffer.array()}
        val application=InstrumentationRegistry.getInstrumentation().targetContext
        val temp=java.io.File(application.cacheDir,"wave-test-"+java.util.UUID.randomUUID()).apply {mkdirs()}
        val isolated=object:android.content.ContextWrapper(application){override fun getCacheDir()=temp}
        try {
            val packed=waveform.attachTo(buffer.array())
            val hash=app.submarine.net.digest(packed)
            val cache=app.submarine.data.AttachmentCache(isolated)
            val embedded=app.submarine.data.VoiceWaveform.load(hash,cache){packed}
            val restored=app.submarine.data.VoiceWaveform.load(hash,app.submarine.data.AttachmentCache(isolated)){error("Audio decoded on cache hit")}
            assertTrue(embedded.levels.contentEquals(restored.levels))
            assertTrue(waveform.levels.indices.all { kotlin.math.abs(waveform.levels[it]-restored.levels[it])<0.005f })
        } finally {temp.deleteRecursively()}
        assertEquals(1000,waveform.durationMs)
        assertTrue(waveform.levels.take(18).average()<waveform.levels.takeLast(18).average()*.5)
    }

    @Test fun shortTapSendsAndDiscardKeepsCaption() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val sendLabel=instrumentation.targetContext.getString(R.string.ui_send)
        val automation=instrumentation.uiAutomation
        automation.serviceInfo=automation.serviceInfo.apply {flags=flags or android.accessibilityservice.AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS}
        fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
            if(node==null) return null
            if((label=="editor" && node.isEditable) || node.contentDescription?.toString()==label || node.text?.toString()==label) return node
            for(i in 0 until node.childCount) find(node.getChild(i),label)?.let {return it}
            return null
        }
        fun bounds(label:String):Rect {
            var rect=Rect()
            var stationary=0
            for(i in 0 until 60) {
                if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
                val node=find(automation.rootInActiveWindow,label) ?: automation.windows.firstNotNullOfOrNull {find(it.root,label)}
                val current=Rect().also {node?.getBoundsInScreen(it)}
                stationary=if(!current.isEmpty && current==rect) stationary+1 else 0
                rect=current
                if(stationary>=3) break
                SystemClock.sleep(80)
            }
            check(stationary>=3) {"Button did not settle: $label"}
            return rect
        }
        fun tap(label:String) {
            val rect=bounds(label)
            val down=SystemClock.uptimeMillis()
            for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                val event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,rect.exactCenterX(),rect.exactCenterY(),0)
                event.source=InputDevice.SOURCE_TOUCHSCREEN
                try {assertTrue(automation.injectInputEvent(event,true))} finally {event.recycle()}
            }
            SystemClock.sleep(150)
            instrumentation.waitForIdleSync()
        }
        val voice=Attachment("test","draft.m4a","audio/x-submarine-voice",1,"")
        val attachments=mutableStateOf(emptyList<Attachment>())
        val sent=AtomicInteger()
        val draft=mutableStateOf("Подпись")
        val quote=mutableStateOf("")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme { Box(androidx.compose.ui.Modifier.fillMaxSize().systemBarsPadding(),contentAlignment=androidx.compose.ui.Alignment.Center) { Column {
                    MessageComposer("test",draft.value,{draft.value=it},false,quote.value,attachments.value,false,
                        cancel={error("Unexpected cancel")},attach={},send={sent.incrementAndGet()},
                        repo=(activity.application as SubmarineApp).repository,onGif={},
                        discardAttachment={attachments.value=attachments.value-it},cancelReply={quote.value=""})
                } } }
            } }
            val compact=bounds("editor")
            val compactAction=bounds(sendLabel)
            assertTrue("The compact composer action is vertically centered",
                kotlin.math.abs(compact.centerY()-compactAction.centerY())<=1)
            val attach="Прикрепить фото, GIF или файл"
            val emoji="Выбрать эмодзи"
            assertEquals(bounds(attach).centerY(),bounds(emoji).centerY())
            scenario.onActivity {draft.value="Первая строка\nВторая строка\nТретья строка"}
            SystemClock.sleep(500)
            val expanded=bounds("editor")
            assertTrue(expanded.width()>compact.width() && expanded.height()>compact.height())
            val expandedAction=bounds(sendLabel)
            assertTrue("The action keeps the same bottom inset while the editor grows",
                kotlin.math.abs((expanded.bottom-expandedAction.bottom)-(compact.bottom-compactAction.bottom))<=1)
            assertEquals(bounds(attach).centerX(),bounds(emoji).centerX())
            assertTrue(bounds(attach).centerY()<bounds(emoji).centerY())
            scenario.onActivity {draft.value="Подпись"}
            SystemClock.sleep(500)
            assertEquals(compact,bounds("editor"))
            scenario.onActivity { quote.value="Проверка плавающей плашки" }
            assertTrue(bounds("Отменить ответ").bottom<=compact.top)
            assertEquals(compact,bounds("editor"))
            tap("Отменить ответ")
            assertTrue(quote.value.isEmpty())
            assertEquals("Подпись",draft.value)
            tap(sendLabel)
            assertEquals(1,sent.get())
            scenario.onActivity { attachments.value=listOf(voice) }
            tap("Убрать голосовое")
            assertTrue(attachments.value.isEmpty())
            assertEquals("Подпись",draft.value)
            val docs=listOf(Attachment("one","Первый.pdf","application/pdf",42,""),Attachment("two","Второй.pdf","application/pdf",77,""))
            scenario.onActivity {attachments.value=docs}
            SystemClock.sleep(300) // Allow the voice popup to finish its exit and the attachment chip to settle.
            tap("Вложения · 2")
            tap("Убрать Первый.pdf")
            assertEquals(listOf(docs.last()),attachments.value)
            tap("Убрать Второй.pdf")
            assertTrue(attachments.value.isEmpty())
            bounds(sendLabel)
            assertEquals(1,sent.get())
        }
    }
}
