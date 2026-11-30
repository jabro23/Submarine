package app.submarine

import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.Attachment
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class VoiceComposerTest {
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
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme { Box(androidx.compose.ui.Modifier.fillMaxSize().systemBarsPadding(),contentAlignment=androidx.compose.ui.Alignment.Center) { Column {
                    MessageComposer("test",draft.value,{draft.value=it},false,"",attachments.value,false,
                        cancel={error("Unexpected cancel")},attach={},send={sent.incrementAndGet()},
                        repo=(activity.application as SubmarineApp).repository,onGif={},
                        discardAttachment={attachments.value=attachments.value-it})
                } } }
            } }
            val compact=bounds("editor")
            val attach="Прикрепить фото, GIF или файл"
            val emoji="Выбрать эмодзи"
            assertEquals(bounds(attach).centerY(),bounds(emoji).centerY())
            scenario.onActivity {draft.value="Первая строка\nВторая строка\nТретья строка"}
            SystemClock.sleep(500)
            val expanded=bounds("editor")
            assertTrue(expanded.width()>compact.width() && expanded.height()>compact.height())
            assertEquals(bounds(attach).centerX(),bounds(emoji).centerX())
            assertTrue(bounds(attach).centerY()<bounds(emoji).centerY())
            scenario.onActivity {draft.value="Подпись"}
            SystemClock.sleep(500)
            assertEquals(compact,bounds("editor"))
            tap("Отправить. Удерживайте для записи голосового")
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
            bounds("Отправить. Удерживайте для записи голосового")
            assertEquals(1,sent.get())
        }
    }
}
