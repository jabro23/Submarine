package app.submarine

import android.content.ContextWrapper
import android.media.*
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.width
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.EncryptedFiles
import app.submarine.data.Repository
import app.submarine.net.digest
import app.submarine.ui.VideoAttachmentPlayer
import app.submarine.ui.LocalPlayerObstacles
import app.submarine.ui.PlayerObstacles
import app.submarine.ui.VideoMessageAnchor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class VideoAttachmentPlayerTest {
    // Generate a silent clip without camera or microphone access.
    private fun clip(target:File,frameCount:Int=80) {
        val software=MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull {
            it.isEncoder && it.isSoftwareOnly && it.supportedTypes.contains("video/avc")
        }
        val codec=if(software!=null) MediaCodec.createByCodecName(software.name) else MediaCodec.createEncoderByType("video/avc")
        val mux=MediaMuxer(target.path,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val format=MediaFormat.createVideoFormat("video/avc",320,240).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE,100_000)
                setInteger(MediaFormat.KEY_FRAME_RATE,10)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,1)
            }
            codec.configure(format,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val info=MediaCodec.BufferInfo()
            val pixels=ByteArray(320*240*3/2) { 96 }
            var frame=0
            var track=-1
            val until=SystemClock.elapsedRealtime()+20_000
            while(true) {
                check(SystemClock.elapsedRealtime()<until)
                if(frame<=frameCount) {
                    val slot=codec.dequeueInputBuffer(5_000)
                    if(slot>=0) {
                        val end=frame==frameCount
                        if(!end) codec.getInputBuffer(slot)!!.apply { clear(); put(pixels) }
                        codec.queueInputBuffer(slot,0,if(end) 0 else pixels.size,frame*100_000L,if(end) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        frame++
                    }
                }
                val slot=codec.dequeueOutputBuffer(info,5_000)
                if(slot==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { track=mux.addTrack(codec.outputFormat); mux.start() }
                if(slot>=0) {
                    if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0) mux.writeSampleData(track,codec.getOutputBuffer(slot)!!,info)
                    codec.releaseOutputBuffer(slot,false)
                    if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0) break
                }
            }
            mux.stop()
        } finally { codec.release(); mux.release() }
    }

    @Test fun floatingPlayerClosesOnCompletionUnlessDisabled() = runBlocking<Unit> {
        val ins=InstrumentationRegistry.getInstrumentation()
        val directory=kotlin.io.path.createTempDirectory(ins.targetContext.cacheDir.toPath(),"video-autoclose-").toFile()
        try {
            val context=object:ContextWrapper(ins.targetContext) { override fun getFilesDir()=directory }
            val repo=Repository(context).also { it.load() }
            assertTrue(repo.state.value.closeFloatingVideoOnEnd)
            val source=File(directory,"short.mp4").also { clip(it,18) }
            val bytes=source.readBytes()
            val attachment=Attachment(newId(),source.name,"video/mp4",bytes.size,digest(bytes))
            EncryptedFiles(context).write("file-${repo.identity.id}-${attachment.id}",bytes)
            repo.send(repo.identity.id,"",attachment=attachment)
            val message=messages(repo.state.value,repo.identity.id,repo.identity.id).single()
            val open=mutableStateOf(true)
            val closed=java.util.concurrent.CountDownLatch(1)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                    Box(Modifier.fillMaxSize()) {
                        if(open.value) VideoAttachmentPlayer(repo,message,close={open.value=false; closed.countDown()},save={},external={})
                    }
                } } }
                assertTrue("Floating playback did not close",closed.await(8,java.util.concurrent.TimeUnit.SECONDS))
                repo.closeFloatingVideoOnEnd(false)
                assertFalse(Repository(context).also { it.load() }.state.value.closeFloatingVideoOnEnd)
                scenario.onActivity { open.value=true }
                fun hasPlay(node:AccessibilityNodeInfo?):Boolean {
                    if(node==null) return false
                    if(node.contentDescription?.toString()==ins.targetContext.getString(R.string.ui_reproduce)) return true
                    return (0 until node.childCount).any { hasPlay(node.getChild(it)) }
                }
                var ended=false
                for(attempt in 0 until 65) {
                    SystemClock.sleep(120)
                    ended=hasPlay(ins.uiAutomation.rootInActiveWindow)
                    if(ended) break
                }
                assertTrue("Playback should stop and offer replay",ended)
                scenario.onActivity { assertTrue("The floating player closed with auto-close disabled",open.value) }
            }
        } finally {
            check(directory.canonicalFile.parentFile==ins.targetContext.cacheDir.canonicalFile)
            directory.deleteRecursively()
        }
    }

    @Test fun thumbAndTrackShareCenterAtBothPlayerWidths() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val wide=mutableStateOf(false)
        var bounds=android.graphics.Rect()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                Box(Modifier.fillMaxSize().background(Color.Black),contentAlignment=androidx.compose.ui.Alignment.Center) {
                    app.submarine.ui.VideoSeekBar(50,100,(if(wide.value) Modifier else Modifier.width(190.dp)).onGloballyPositioned { layout ->
                        val origin=layout.localToScreen(Offset.Zero)
                        bounds=android.graphics.Rect(origin.x.toInt(),origin.y.toInt(),origin.x.toInt()+layout.size.width,origin.y.toInt()+layout.size.height)
                    }) {}
                }
            } }
            for(full in listOf(false,true)) {
                scenario.onActivity { wide.value=full }
                Thread.sleep(400)
                val rect=android.graphics.Rect(bounds)
                val frame=ins.uiAutomation.takeScreenshot()
                try {
                    fun centerAt(x:Int,accept:(Int)->Boolean):Float {
                        val pixels=(rect.top until rect.bottom).filter { accept(frame.getPixel(x,it)) }
                        assertTrue("Missing seek bar pixels at $x",pixels.isNotEmpty())
                        return (pixels.first()+pixels.last())/2f
                    }
                    val knob=centerAt(rect.centerX()) { android.graphics.Color.red(it)>240 && android.graphics.Color.green(it)>240 }
                    val track=centerAt(rect.left+rect.width()/4) { android.graphics.Color.green(it)>180 && android.graphics.Color.red(it)<180 }
                    assertTrue("full=$full thumb=$knob track=$track",kotlin.math.abs(knob-track)<=1f)
                } finally { frame.recycle() }
            }
        }
    }

    @Test fun miniPlayerCoversTheMessageAndFloatsWhenItLeavesTheViewport() = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val root=File(ins.targetContext.cacheDir,"video-anchor-"+newId()).apply { mkdirs() }
        try {
            val context=object:ContextWrapper(ins.targetContext) { override fun getFilesDir()=root }
            val repo=Repository(context).also { it.load() }
            val clipFile=File(root,"clip.mp4").also { clip(it) }
            val bytes=clipFile.readBytes()
            val attachment=Attachment(newId(),clipFile.name,"video/mp4",bytes.size,digest(bytes))
            EncryptedFiles(context).write("file-${repo.identity.id}-${attachment.id}",bytes)
            repo.send(repo.identity.id,"",attachment=attachment)
            val message=messages(repo.state.value,repo.identity.id,repo.identity.id).single()
            val obstacles=PlayerObstacles()
            val sourceVisible=mutableStateOf(true)
            val anchor=java.util.concurrent.atomic.AtomicReference<androidx.compose.ui.geometry.Rect>()
            fun sample(card:androidx.compose.ui.geometry.Rect):Int {
                val bitmap=ins.uiAutomation.takeScreenshot()
                return try {
                    android.graphics.Color.red(bitmap.getPixel(card.center.x.toInt(),card.center.y.toInt()))
                } finally { bitmap.recycle() }
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        Box(Modifier.fillMaxSize().background(Color.White).onGloballyPositioned {
                            val area=it.boundsInWindow()
                            if(area.width>0f && area.height>0f) {
                                obstacles.viewport=area
                                val card=androidx.compose.ui.geometry.Rect(area.left,area.top+area.height*.69f,
                                    area.left+area.width*.55f,area.top+area.height*.78f)
                                anchor.set(card)
                                obstacles.videoAnchors[message.base.id]=VideoMessageAnchor(card,false)
                            }
                        }) {
                            CompositionLocalProvider(LocalPlayerObstacles provides obstacles) {
                                VideoAttachmentPlayer(repo,message,{},{},{},sourceVisible=sourceVisible.value)
                            }
                        }
                    }
                } }
                fun awaitCover(expected:String?) {
                    var covered:String?=null
                    repeat(60) {
                        scenario.onActivity { covered=obstacles.coveredVideo }
                        if(covered==expected) return
                        Thread.sleep(100)
                    }
                    error("Expected source coverage=${expected!=null}, actual=${covered!=null}, anchor=${anchor.get()}")
                }
                awaitCover(message.base.id)
                Thread.sleep(400)
                val card=checkNotNull(anchor.get())
                val covered=sample(card)
                assertTrue("The video is drawn over the source card",covered<220)
                scenario.onActivity { sourceVisible.value=false }
                awaitCover(null)
                Thread.sleep(400)
                assertTrue("Detached video leaves the source unobstructed",sample(card)>covered+25)
                scenario.onActivity { sourceVisible.value=true }
                awaitCover(message.base.id)
                Thread.sleep(400)
                assertTrue("Returning to the message docks the video again",sample(card)<220)
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun playPauseRotateAndMinimize() = runBlocking<Unit> {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext
        val root=File(app.cacheDir,"video-player-"+newId()).apply { mkdirs() }
        try {
            val source=File(root,"clip.mp4")
            clip(source)
            val bytes=source.readBytes()
            val context=object:ContextWrapper(app){override fun getFilesDir()=root}
            val repo=Repository(context).also { it.load() }
            val file=Attachment(newId(),source.name,"video/mp4",bytes.size,digest(bytes))
            EncryptedFiles(context).write("file-${repo.identity.id}-${file.id}",bytes)
            repo.send(repo.identity.id,"",attachment=file)
            val message=messages(repo.state.value,repo.identity.id,repo.identity.id).single()
            val open=mutableStateOf(true)
            val sourceVisible=mutableStateOf(true)
            var forwarded=false
            fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
                if(node==null || node.contentDescription==label) return node
                for(i in 0 until node.childCount) find(node.getChild(i),label)?.let { return it }
                return null
            }
            fun click(label:String) {
                repeat(60) {
                    if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                    var node=find(ins.uiAutomation.rootInActiveWindow,label)
                    while(node!=null && !node.isClickable) node=node.parent
                    if(node?.performAction(AccessibilityNodeInfo.ACTION_CLICK)==true) return
                    Thread.sleep(100)
                }
                error("Missing video control: "+label)
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { it.setContent { MaterialTheme {
                    Box(Modifier.fillMaxSize().background(Color.White)) {
                        if(open.value) VideoAttachmentPlayer(repo,message,{open.value=false},{},{},{forwarded=true},sourceVisible.value)
                    }
                } } }
                click("Пауза")
                fun slider(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
                    if (node == null) return null
                    if (node.rangeInfo?.max?.let { it > 1_000 } == true && node.actionList.any {
                        it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id
                    }) return node
                    for (index in 0 until node.childCount) slider(node.getChild(index))?.let { return it }
                    return null
                }
                fun awaitPosition(test: (Float) -> Boolean): AccessibilityNodeInfo {
                    repeat(40) {
                        if (android.os.Build.VERSION.SDK_INT >= 33) ins.uiAutomation.clearCache()
                        val node = slider(ins.uiAutomation.rootInActiveWindow)
                        if (node != null && test(node.rangeInfo.current)) return node
                        Thread.sleep(60)
                    }
                    error("Video did not reach the expected position")
                }
                fun seekAndResume(target: Float) {
                    val node = awaitPosition { true }
                    assertTrue(node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id,
                        android.os.Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, target) }))
                    awaitPosition { it in (target - 250)..(target + 250) }
                    click("Воспроизвести")
                    awaitPosition { it > target + 250 }
                    click("Пауза")
                }
                seekAndResume(2_000f)
                fun sample():Int {
                    val closeButton=requireNotNull(find(ins.uiAutomation.rootInActiveWindow,"Закрыть видео"))
                    val bounds=android.graphics.Rect().also(closeButton::getBoundsInScreen)
                    val bitmap=ins.uiAutomation.takeScreenshot()
                    try {
                        val density=app.resources.displayMetrics.density
                        return android.graphics.Color.red(bitmap.getPixel(bounds.centerX(),bounds.centerY()+(52*density).toInt()))
                    } finally { bitmap.recycle() }
                }
                Thread.sleep(350)
                val opaque=sample()
                scenario.onActivity { sourceVisible.value=false }
                Thread.sleep(400)
                assertTrue("Mini player should reveal the white chat background",sample()>opaque+25)
                scenario.onActivity { sourceVisible.value=true }
                Thread.sleep(400)
                assertTrue(kotlin.math.abs(sample()-opaque)<10)
                click("Изменить размер плеера")
                seekAndResume(4_000f)
                click("Инструменты видео")
                click("Свернуть инструменты")
                click("Инструменты видео")
                click("Переслать видео")
                scenario.onActivity { assertTrue(forwarded) }
                click("Повернуть видео")
                click("Изменить размер плеера")
                ins.waitForIdleSync()
                scenario.onActivity { assertTrue(open.value); open.value=false }
            }
        } finally { root.deleteRecursively() }
    }
}
