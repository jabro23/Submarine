package app.submarine

import android.os.Bundle
import android.graphics.Rect
import android.content.ContextWrapper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.Window
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.layout.ime
import androidx.compose.ui.focus.focusRequester
import app.submarine.ui.menuCard
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Density
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.zIndex
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.SubmarineTheme
import app.submarine.ui.ActionConfirmationDialog
import app.submarine.ui.HistorySearchRow
import app.submarine.ui.AboutScreen
import app.submarine.ui.MessageHistorySearch
import app.submarine.ui.MessageMenuDialog
import app.submarine.ui.SavedGifThumbnail
import app.submarine.ui.GroupPage
import app.submarine.ui.LocalBlurRadius
import app.submarine.ui.LocalCardBackdrop
import app.submarine.ui.MediaDialog
import app.submarine.ui.SceneWallpaper
import app.submarine.ui.WallpaperBackdrop
import app.submarine.ui.cardBackdrop
import app.submarine.ui.captureScrolledBackdrop
import app.submarine.ui.drawScrolledBackdrop
import app.submarine.ui.overlap
import app.submarine.ui.rememberScrolledBackdrop
import app.submarine.ui.replySwipeHistory
import app.submarine.core.asMessage
import app.submarine.ui.scrollDecoration
import app.submarine.ui.underlapScrollPanels
import app.submarine.ui.videoCircleBubbles
import app.submarine.core.Peer
import app.submarine.core.SubGroup
import app.submarine.core.VaultState
import app.submarine.core.newId
import app.submarine.data.Repository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class ConversationToolsUiTest {
    @Test fun focusedMenuPrioritizesCommandsAboveKeyboard() {
        val zoom=app.submarine.ui.MessageZoom()
        val focus=androidx.compose.ui.focus.FocusRequester()
        var keyboardTop=0
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    CompositionLocalProvider(app.submarine.ui.LocalMessageZoom provides zoom) {
                        val density=androidx.compose.ui.platform.LocalDensity.current
                        val ime=androidx.compose.foundation.layout.WindowInsets.ime
                        val keyboard=androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
                        Box(Modifier.fillMaxSize()) {
                            androidx.compose.material3.TextField("",{},Modifier.focusRequester(focus))
                            Box(Modifier.size(280.dp,120.dp).menuCard("message"))
                            if(zoom.focused!=null) MessageMenuDialog("Menu","",{},null,"message",
                                reactions={ app.submarine.ui.ReactionPicker { } },primary={
                                app.submarine.ui.PrimaryMessageCommands({}, {}, {}, {})
                            }) {
                                repeat(8) { Text("Extra action $it",Modifier.height(48.dp)) }
                            }
                            app.submarine.ui.MessageZoomOverlay()
                        }
                        LaunchedEffect(Unit) {
                            withFrameNanos { }
                            focus.requestFocus()
                            keyboard?.show()
                            while(true) {
                                withFrameNanos { }
                                keyboardTop=activity.window.decorView.height-ime.getBottom(density)
                            }
                        }
                    }
                }
            } }
            val deadline=android.os.SystemClock.uptimeMillis()+4_000
            while(keyboardTop==0 || keyboardTop>=instrumentation.targetContext.resources.displayMetrics.heightPixels-100) {
                if(android.os.SystemClock.uptimeMillis()>=deadline) break
                Thread.sleep(100)
            }
            scenario.onActivity {
                assertTrue(keyboardTop<it.window.decorView.height-100)
                zoom.focused="message"
            }
            val reaction=checkNotNull(await { it.text?.toString()==app.submarine.core.reactionChoices.first() })
            val reactionBounds=Rect()
            reaction.getBoundsInScreen(reactionBounds)
            var bottom=reactionBounds.bottom
            for(label in listOf("ui_edit","ui_answer_2","ui_forward","ui_select")) {
                val context=instrumentation.targetContext
                val text=context.getString(context.resources.getIdentifier(label,"string",context.packageName))
                val node=checkNotNull(await { it.text?.toString()==text })
                val bounds=Rect()
                node.getBoundsInScreen(bounds)
                assertTrue("$label $bounds keyboard=$keyboardTop",bounds.top>=bottom && bounds.bottom<=keyboardTop)
                bottom=bounds.bottom
            }
        }
    }

    private val instrumentation=InstrumentationRegistry.getInstrumentation()

    @Test fun extraGlassCompilesOnTheDevice() {
        org.junit.Assume.assumeTrue(app.submarine.ui.supportsLiquidGlass)
        instrumentation.runOnMainSync {
            val pass=app.submarine.ui.panelBackdropPass(androidx.compose.ui.geometry.Size(420f,160f),
                2f,8f,app.submarine.core.GlassStyle.EXTRA,cornerRadius=48f)
            assertFalse("Extra glass fell back to plain blur",pass.effect is androidx.compose.ui.graphics.BlurEffect)
        }
    }

    @Test fun submarinePortholeAndHighlightAreVisible() {
        val rim=mutableStateOf(0)
        val frame=AtomicReference<Rect>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                activity.setContent { SubmarineTheme(dark=true,palette="amber") {
                    Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                        app.submarine.ui.ConnectionSubmarine(app.submarine.net.ServiceAccess.GOOGLE,
                            Modifier.size(100.dp).onGloballyPositioned {
                                val p=it.localToScreen(Offset.Zero)
                                frame.set(Rect(p.x.toInt(),p.y.toInt(),p.x.toInt()+it.size.width,p.y.toInt()+it.size.height))
                            },compact=true,portholeStyle=app.submarine.core.VideoPortholeStyle.DOUBLE.takeIf { rim.value==2 },
                            thinRim=rim.value==1,shine=rim.value==2)
                    }
                } }
            }
            fun measure():Triple<Int,Int,Int> {
                val rect=checkNotNull(frame.get())
                val image=instrumentation.uiAutomation.takeScreenshot()
                try {
                    fun at(x:Float,y:Float)=image.getPixel(rect.left+(rect.width()*x).toInt(),rect.top+(rect.height()*y).toInt())
                    val ring=(39..61).sumOf { android.graphics.Color.red(at(it/100f,.045f)) }
                    val highlight=(20..39).sumOf { android.graphics.Color.red(at(it/100f,.24f)) }
                    val thin=(46..54).sumOf { android.graphics.Color.red(at(it/100f,.010f)) }
                    return Triple(ring,highlight,thin)
                } finally { image.recycle() }
            }
            instrumentation.waitForIdleSync()
            Thread.sleep(250)
            val before=measure()
            scenario.onActivity { rim.value=1 }
            Thread.sleep(250)
            val thin=measure()
            assertTrue("Thin rim should be visible: $before / $thin",thin.third>before.third+160)
            scenario.onActivity { rim.value=2 }
            Thread.sleep(400)
            val after=measure()
            assertTrue("Tinted rim should be visible: $before / $after",after.first>before.first+500)
            assertTrue("Highlight should lift the scene: $before / $after",after.second>before.second+160)
        }
    }

    @Test fun typingIndicatorCanMoveFromHeaderToAboveComposer() {
        val context=instrumentation.targetContext
        val root=java.io.File(context.cacheDir,"typing-placement-${newId()}").apply { mkdirs() }
        val sandbox=object:ContextWrapper(context) { override fun getFilesDir()=root }
        val repo=Repository(sandbox,app.submarine.net.Identity("typing-placement"))
        val peer=Peer(id=newId(),name="Typing test",host="")
        try {
            runBlocking { repo.load() }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val label=context.getString(R.string.status_typing)
                val link=app.submarine.net.LinkState(typingUntil=android.os.SystemClock.elapsedRealtime()+60_000)
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        ChatScreen(repo=repo,chat=peer.id,peer=peer,messages=emptyList(),link=link,
                            draft="",onDraft={},quote="",editing=false,files=emptyList(),busy=false,
                            back={},cancel={},attach={},send={},call={},exportHistory={},clearHistory={},
                            replySelection={},forwardSelection={},selected=emptySet(),toggle={},clearSelection={},
                            deleteSelection={},editSelection={},menu={},open={},save={},info={})
                    }
                } }
                fun labelBounds(at:(Rect)->Boolean={true}):Rect = Rect().also(checkNotNull(await {
                    it.isVisibleToUser && it.text?.toString()==label && at(Rect().also(it::getBoundsInScreen))
                })::getBoundsInScreen)
                val composer=Rect().also(checkNotNull(await { it.isEditable })::getBoundsInScreen)
                val lower=labelBounds { it.top>composer.top-composer.height()*2 }
                assertTrue(lower.bottom<=composer.top)
                assertTrue(lower.left<composer.centerX())
                runBlocking { repo.typingStatusBelowComposer(false) }
                assertTrue(labelBounds { it.bottom<lower.top }.bottom<lower.top)
                runBlocking { repo.typingStatusBelowComposer(true) }
                labelBounds { it.top>composer.top-composer.height()*2 }
                runBlocking { repo.internetMessages(false) }
                assertTrue(labelBounds { it.bottom<lower.top }.bottom<lower.top)
            }
        } finally {
            check(root.canonicalFile.parentFile==context.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }

    @Test fun projectTelegramButtonsShareADesignAndOpenTheirOwnLinks() {
        val opened=AtomicReference<String>()
        val handler=object:UriHandler {
            override fun openUri(uri:String) { opened.set(uri) }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var channelText:String
            lateinit var groupText:String
            scenario.onActivity { activity ->
                channelText=activity.getString(R.string.ui_telegram_channel_of_the_project)
                groupText=activity.getString(R.string.ui_project_telegram_group)
                activity.setContent { MaterialTheme {
                CompositionLocalProvider(LocalUriHandler provides handler,LocalDensity provides Density(1f)) {
                    Box(Modifier.fillMaxSize().systemBarsPadding()) {
                        AboutScreen((activity.application as SubmarineApp).repository,{},{},{})
                    }
                }
            } } }
            fun button(label:String):AccessibilityNodeInfo? {
                val renderedLabel=find { it.isVisibleToUser && it.text?.toString()==label } ?: return null
                return generateSequence(renderedLabel) { it.parent }.firstOrNull { it.isClickable }
            }
            repeat(8) {
                val channel=button(channelText)
                val group=button(groupText)
                if(channel!=null && group!=null) {
                    val channelBounds=Rect().also(channel::getBoundsInScreen)
                    val groupBounds=Rect().also(group::getBoundsInScreen)
                    assertEquals(channelBounds.left,groupBounds.left)
                    assertEquals(channelBounds.right,groupBounds.right)
                    assertTrue(channel.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    instrumentation.waitForIdleSync()
                    assertEquals("https://t.me/submarinedev",opened.get())
                    assertTrue(group.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    instrumentation.waitForIdleSync()
                    assertEquals("https://t.me/+ymdPGzUgqTo5ODYy",opened.get())
                    return@use
                }
                find { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                Thread.sleep(350)
            }
            fail("Both Telegram buttons must be visible and clickable")
        }
    }

    @Test fun quickMenuSamplesTheRecordedConversation() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT>=31)
        val sample=AtomicReference<Offset>()
        val window=AtomicReference<Window>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    CompositionLocalProvider(LocalCardBackdrop provides WallpaperBackdrop(),LocalBlurRadius provides 10f) {
                        val history=checkNotNull(rememberScrolledBackdrop())
                        Box(Modifier.fillMaxSize().background(Color.Black).onGloballyPositioned {
                            history.origin=it.localToScreen(Offset.Zero)
                        }.drawWithContent {
                            history.layer.record { drawRect(Color.Magenta) }
                            drawContent()
                        }) {
                            MessageMenuDialog("Quick menu test","",close={},historyBackdrop=history) {
                                window.set((LocalView.current.parent as DialogWindowProvider).window)
                                Box(Modifier.fillMaxWidth().height(64.dp).onGloballyPositioned {
                                    sample.set(it.localToScreen(Offset(it.size.width/2f,it.size.height/2f)))
                                })
                            }
                        }
                    }
                }
            } }
            assertNotNull(await { it.text?.toString()=="Quick menu test" })
            Thread.sleep(350)
            instrumentation.runOnMainSync {
                assertEquals(0,checkNotNull(window.get()).attributes.flags and android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
            }
            val point=checkNotNull(sample.get())
            val screenshot=instrumentation.uiAutomation.takeScreenshot()
            try {
                val color=screenshot.getPixel(point.x.toInt(),point.y.toInt())
                val green=android.graphics.Color.green(color)
                assertTrue("The menu did not draw the recorded history at $point",
                    android.graphics.Color.red(color)>green+35 && android.graphics.Color.blue(color)>green+35)
            } finally { screenshot.recycle() }
        }
    }

    @Test fun clearHistoryRequiresAnExplicitConfirmationAfterTheCountdown() {
        val shown=mutableStateOf(true)
        val cleared=java.util.concurrent.atomic.AtomicBoolean(false)
        val label="Clear history fixture"
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                if(shown.value) ActionConfirmationDialog(title="History fixture",confirmLabel=label,
                    enabled=true,destructive=true,delaySeconds=5,countdownLabel=R.string.clear_history_countdown,
                    close={shown.value=false},confirm={cleared.set(true)})
            } } }
            val countdowns=(1..5).map { instrumentation.targetContext.getString(R.string.clear_history_countdown,it) }
            fun button(node:AccessibilityNodeInfo)=generateSequence(node) { it.parent }.first {
                it.className=="android.widget.Button" || it.isClickable || !it.isEnabled
            }
            val counting=button(checkNotNull(await { it.text?.toString() in countdowns }))
            assertFalse(counting.isEnabled)
            val ready=button(checkNotNull(await { it.text?.toString()==label }))
            assertTrue(ready.isEnabled)
            assertFalse(cleared.get())
            assertTrue(ready.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            awaitHidden { it.text?.toString()==label }
            assertTrue(cleared.get())
        }
    }

    @Test fun loadingAWideGifKeepsTheGridRowsInPlace() {
        val image=mutableStateOf<android.graphics.Bitmap?>(null)
        val frame=AtomicReference<IntSize>()
        val nextRow=AtomicReference<Float>()
        val wide=android.graphics.Bitmap.createBitmap(140,32,android.graphics.Bitmap.Config.ARGB_8888)
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var description:String
                scenario.onActivity { activity ->
                    description=activity.getString(R.string.saved_gif_preview)
                    activity.setContent {
                        MaterialTheme {
                            Column(Modifier.width(100.dp)) {
                                SavedGifThumbnail(image.value,Modifier.onGloballyPositioned { frame.set(it.size) })
                                SavedGifThumbnail(null,Modifier.onGloballyPositioned {
                                    nextRow.set(it.localToScreen(Offset.Zero).y)
                                })
                            }
                        }
                    }
                }
                assertNotNull(await { it.text?.toString()=="GIF" })
                val beforeFrame=checkNotNull(frame.get())
                val beforeRow=checkNotNull(nextRow.get())
                instrumentation.runOnMainSync { image.value=wide }
                assertNotNull(await { it.contentDescription?.toString()==description })
                assertEquals(beforeFrame,frame.get())
                assertEquals(beforeRow,nextRow.get())
            }
        } finally { wide.recycle() }
    }

    @Test fun videoAudioEnvelopeKeepsShortStereoPulseSeparateFromSilence()=runBlocking<Unit> {
        val rate=48000
        val frames=rate*4
        val dataSize=frames*4
        val wav=java.nio.ByteBuffer.allocate(44+dataSize).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36+dataSize).put("WAVEfmt ".toByteArray()).putInt(16)
        wav.putShort(1).putShort(2).putInt(rate).putInt(rate*4).putShort(4).putShort(16)
        wav.put("data".toByteArray()).putInt(dataSize)
        for(frame in 0 until frames) {
            val ms=frame*1000/rate
            val right=if(ms in 1208..1237) (10000*kotlin.math.sin(2*Math.PI*440*frame/rate)).toInt() else 0
            wav.putShort(0).putShort(right.toShort())
        }
        val envelope=app.submarine.data.VoiceWaveform.videoLevels(wav.array())
        assertEquals(0f,envelope.levelAt(1190))
        assertTrue(envelope.levelAt(1220)>.07f)
        assertEquals(0f,envelope.levelAt(1258))
        assertEquals(0f,envelope.levelAt(4000))
    }

    @Test fun headerEqualizerReadsDifferentFrequencyBandsAfterSeeking()=runBlocking<Unit> {
        val rate=48000
        val frames=rate*4
        val dataSize=frames*2
        val wav=java.nio.ByteBuffer.allocate(44+dataSize).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36+dataSize).put("WAVEfmt ".toByteArray()).putInt(16)
        wav.putShort(1).putShort(1).putInt(rate).putInt(rate*2).putShort(2).putShort(16)
        wav.put("data".toByteArray()).putInt(dataSize)
        for(frame in 0 until frames) {
            val ms=frame*1000/rate
            val frequency=when {
                ms<1200 -> 0.0
                ms<3100 -> 187.5
                else -> 4500.0
            }
            wav.putShort((15000*kotlin.math.sin(2*Math.PI*frequency*frame/rate)).toInt().toShort())
        }
        val track=app.submarine.data.AudioSpectrumTrack(wav.array())
        assertTrue(track.bandsAt(0).all { it<.01f })
        val bass=track.bandsAt(1600)
        val treble=track.bandsAt(3300)
        assertEquals(24,bass.size)
        val bassPeak=bass.indices.maxBy { bass[it] }
        assertTrue(bassPeak in 4..5)
        assertEquals(19,treble.indices.maxBy { treble[it] })
        assertTrue(bass[bassPeak]>.5f && treble[19]>.5f)
    }

    @Test fun dialogWindowBlurFadesBeforeTheDialogIsRemoved() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT>=31)
        org.junit.Assume.assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        val shown=mutableStateOf(true)
        val native=AtomicReference<Window>()
        val close=AtomicReference<()->Unit>()
        val fullRadius=java.util.concurrent.atomic.AtomicInteger()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                CompositionLocalProvider(LocalBlurRadius provides 22f) {
                    if(shown.value) MediaDialog({shown.value=false}) { dismiss ->
                        close.set(dismiss)
                        native.set((LocalView.current.parent as DialogWindowProvider).window)
                        fullRadius.set(with(LocalDensity.current) {22.dp.roundToPx()})
                        Box(Modifier.size(180.dp))
                    }
                }
            } } }
            Thread.sleep(370)
            val window=checkNotNull(native.get())
            instrumentation.runOnMainSync { assertEquals(fullRadius.get(),window.attributes.blurBehindRadius) }
            instrumentation.runOnMainSync { checkNotNull(close.get()).invoke() }
            val observed=java.util.concurrent.atomic.AtomicBoolean(false)
            repeat(30) {
                instrumentation.runOnMainSync {
                    if(shown.value && window.attributes.blurBehindRadius in 1 until fullRadius.get()) observed.set(true)
                }
                if(!shown.value) return@repeat
                Thread.sleep(12)
            }
            assertTrue("The blur stayed at its full radius while the dialog closed",observed.get())
            assertFalse(shown.value)
        }
    }

    @Test fun listContinuesBehindBothGlassPanels() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT>=31)
        val frame=AtomicReference<Rect>()
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                CompositionLocalProvider(LocalCardBackdrop provides WallpaperBackdrop(),LocalBlurRadius provides 6f) {
                    val backdrop=rememberScrolledBackdrop()
                    val scroll=rememberLazyListState(4)
                    Box(Modifier.fillMaxSize().systemBarsPadding()) {
                    Column(Modifier.fillMaxSize().background(Color.Black).onGloballyPositioned {
                        val position=it.localToScreen(Offset.Zero)
                        frame.set(Rect(position.x.toInt(),position.y.toInt(),position.x.toInt()+it.size.width,position.y.toInt()+it.size.height))
                    }) {
                        val panel=Modifier.fillMaxWidth().height(64.dp).zIndex(1f)
                        Box(panel.drawScrolledBackdrop(backdrop))
                        LazyColumn(Modifier.weight(1f).fillMaxWidth().underlapScrollPanels(backdrop)
                            .captureScrolledBackdrop(backdrop).scrollDecoration(scroll,transparentEdges=true),state=scroll,
                            contentPadding=PaddingValues(vertical=backdrop.overlap)) {
                            items(44) { Box(Modifier.fillMaxWidth().height(40.dp).background(Color.Red)) }
                        }
                        Box(panel.drawScrolledBackdrop(backdrop))
                    }
                    }
                }
            } } }
            instrumentation.waitForIdleSync()
            val density=instrumentation.targetContext.resources.displayMetrics.density
            fun pixels(dp:Int)=(dp*density).toInt()
            repeat(20) {
                Thread.sleep(120)
                val bounds=frame.get() ?: return@repeat
                val screenshot=instrumentation.uiAutomation.takeScreenshot()
                try {
                    fun red(y:Int):Int {
                        val color=screenshot.getPixel(bounds.left+bounds.width()/4,y)
                        return android.graphics.Color.red(color)-android.graphics.Color.green(color)
                    }
                    if(red(bounds.top+pixels(54))>45 && red(bounds.bottom-pixels(54))>45) {
                        val topEdge=red(bounds.top+pixels(14))
                        val bottomEdge=red(bounds.bottom-pixels(14))
                        assertTrue("Outer edges should have faded out: top=$topEdge, bottom=$bottomEdge",topEdge<15 && bottomEdge<15)
                        return@use
                    }
                } finally { screenshot.recycle() }
            }
            fail("Scrolled content did not reach both glass panels")
        }
    }

    @Test fun wallpaperIsSharpOutsideFloatingAndComposerSurfaces()=runBlocking<Unit> {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT>=31)
        val dark=InstrumentationRegistry.getArguments().getString("appearanceTheme")=="dark"
        val app=instrumentation.targetContext
        val root=java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(),"frosted-wallpaper-").toFile()
        val repo=Repository(object:ContextWrapper(app){override fun getFilesDir()=root})
        try {
            repo.load()
            val image=android.graphics.Bitmap.createBitmap(480,900,android.graphics.Bitmap.Config.ARGB_8888)
            val pixels=IntArray(480*900) { if((it%480)/6%2==0) android.graphics.Color.WHITE else android.graphics.Color.BLACK }
            image.setPixels(pixels,0,480,0,0,480,900)
            val file=root.resolve("stripes.png")
            file.outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
            image.recycle()
            repo.wallpaper(false,android.net.Uri.fromFile(file))
            val key=repo.state.value.chatWallpaper
            val backdrop=WallpaperBackdrop()
            val frame=AtomicReference<Rect>()
            val previewOnly=mutableStateOf(false)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    // This fixture replaces AppLockGate before it can clear the startup flag.
                    activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
                    activity.setContent { SubmarineTheme(dark=dark) {
                    CompositionLocalProvider(LocalCardBackdrop provides backdrop,LocalBlurRadius provides 14f) {
                        Box(Modifier.fillMaxSize().onGloballyPositioned {
                            val point=it.localToScreen(Offset.Zero)
                            frame.set(Rect(point.x.toInt(),point.y.toInt(),point.x.toInt()+it.size.width,point.y.toInt()+it.size.height))
                        }) {
                            if(previewOnly.value) {
                                Box(Modifier.fillMaxSize().background(Color.Black))
                                Box(Modifier.align(Alignment.Center).size(180.dp,76.dp)) {
                                    SceneWallpaper(repo,key,brightness=1f)
                                }
                            } else {
                                SceneWallpaper(repo,key,brightness=1f,regions=backdrop)
                                Box(Modifier.align(Alignment.Center).size(112.dp,56.dp).cardBackdrop(CircleShape))
                                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(100.dp).cardBackdrop(0.dp))
                            }
                        }
                    }
                } } }
                var contrasts=Triple(0,255,255)
                for(attempt in 0 until 24) {
                    Thread.sleep(100)
                    val bounds=frame.get() ?: continue
                    val screenshot=instrumentation.uiAutomation.takeScreenshot()
                    try {
                        val x=bounds.centerX()
                        val y=bounds.centerY()
                        val sample=bounds.width()/11
                        val lower=bounds.bottom-(56*app.resources.displayMetrics.density).toInt()
                        fun contrast(row:Int):Int {
                            val values=(x-sample..x+sample).map { android.graphics.Color.green(screenshot.getPixel(it,row)) }
                            return values.max()-values.min()
                        }
                        contrasts=Triple(contrast(y-bounds.height()/6),contrast(y),contrast(lower))
                        if(contrasts.first>160 && contrasts.second<65 && contrasts.third<65) break
                    } finally { screenshot.recycle() }
                }
                assertTrue("Wallpaper / floating panel / lower panel contrast: $contrasts",
                    contrasts.first>160 && contrasts.second<65 && contrasts.third<65)
                instrumentation.runOnMainSync { previewOnly.value=true }
                instrumentation.waitForIdleSync()
                Thread.sleep(400)
                val bounds=checkNotNull(frame.get())
                val screenshot=instrumentation.uiAutomation.takeScreenshot()
                try {
                    val x=bounds.centerX()
                    val y=bounds.centerY()
                    val range=x-bounds.width()/11..x+bounds.width()/11
                    assertTrue(range.any { android.graphics.Color.green(screenshot.getPixel(it,y))>200 })
                    assertTrue(range.all { android.graphics.Color.green(screenshot.getPixel(it,y-bounds.height()/10))<10 })
                } finally { screenshot.recycle() }

                val admin="a".repeat(64)
                val group=SubGroup(newId(),admin,"Группа с обоями",setOf(repo.identity.id,admin))
                scenario.onActivity { activity -> activity.setContent { SubmarineTheme(dark=dark) {
                    GroupPage(repo,VaultState(groups=listOf(group),chatWallpaper=key,wallpaperBrightness=mapOf("group" to 1f),
                        themeMode=if(dark) "dark" else "light"),
                        group.id,open={},save={},forward={},close={})
                } } }
                var heading=checkNotNull(await { it.text?.toString()==group.title })
                while(!heading.isClickable) heading=checkNotNull(heading.parent)
                assertTrue(heading.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                assertNotNull(await { it.text?.toString()=="О группе" })
                Thread.sleep(400)
                var navigationInset=0
                scenario.onActivity { activity ->
                    navigationInset=activity.window.decorView.rootWindowInsets
                        ?.getInsets(android.view.WindowInsets.Type.navigationBars())?.bottom ?: 0
                }
                val info=instrumentation.uiAutomation.takeScreenshot()
                try {
                    val row=(info.height*.78).toInt()
                    val values=(info.width/4..info.width*3/4).map {android.graphics.Color.green(info.getPixel(it,row))}
                    assertTrue("Group info covered its wallpaper",values.max()-values.min()>160)
                    if(navigationInset>0) {
                        val insetRow=info.height-navigationInset/2-1
                        val nav=(info.width/5..info.width*2/5).map {android.graphics.Color.green(info.getPixel(it,insetRow))}
                        assertTrue("Group wallpaper lost its detail under system navigation",nav.max()-nav.min()>140)
                    }
                } finally { info.recycle() }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun composerAttachmentAppearsOnlyForEmptyText() {
        val draft=mutableStateOf("")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                MessageComposer("fixture",draft.value,{draft.value=it},false,"",emptyList(),false,{},{},{},
                    attachmentInside=true)
            } } }
            val label="Прикрепить файл в поле ввода"
            assertNotNull(await { it.contentDescription?.toString()==label })
            assertNull(find { it.contentDescription?.toString()=="Прикрепить фото, GIF или файл" })
            val emptyEditor=Rect()
            checkNotNull(await { it.isEditable }).getBoundsInScreen(emptyEditor)
            instrumentation.runOnMainSync {draft.value="Сообщение"}
            awaitHidden { it.contentDescription?.toString()==label }
            val filledEditor=Rect()
            checkNotNull(await { it.isEditable }).getBoundsInScreen(filledEditor)
            assertEquals(emptyEditor.height(),filledEditor.height())
            instrumentation.runOnMainSync {draft.value=""}
            assertNotNull(await { it.contentDescription?.toString()==label })
        }
    }

    @Test fun searchSelectsTheMatchingMessage() {
        val result=AtomicReference<String?>()
        val shown=mutableStateOf(true)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                if(shown.value) MessageHistorySearch(listOf(HistorySearchRow("first","Архив оформления","",100L),
                    HistorySearchRow("second","Кольцо иллюминатора","",200L)),onClose={shown.value=false},onResult=result::set)
            } } }
            val headerBefore=Rect()
            checkNotNull(await {it.text?.toString()=="Поиск сообщений"}).getBoundsInScreen(headerBefore)
            val editor=checkNotNull(await {it.isEditable})
            assertTrue(editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,"иллюминатора")
            }))
            var match=checkNotNull(await { it.text?.toString()=="Кольцо иллюминатора" })
            val headerAfter=Rect()
            checkNotNull(await {it.text?.toString()=="Поиск сообщений"}).getBoundsInScreen(headerAfter)
            assertEquals(headerBefore.top,headerAfter.top)
            while(!match.isClickable) match=checkNotNull(match.parent)
            assertTrue(match.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            awaitHidden { it.text?.toString()=="Поиск сообщений" }
            instrumentation.waitForIdleSync()
            assertEquals("second",result.get())
        }
    }

    @Test fun groupReplySwipeSelectsIncomingAndOutgoingMessages() = runBlocking {
        val context=instrumentation.targetContext
        val root=java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(),"group-reply-").toFile()
        val repo=Repository(object:ContextWrapper(context){override fun getFilesDir()=root})
        val peer=Peer("a".repeat(64),"Проверка","")
        val time=System.currentTimeMillis()
        val lines=listOf(
            app.submarine.core.GroupLine("incoming1",peer.id,"Проверка","Первое сообщение",time),
            app.submarine.core.GroupLine("incoming2",peer.id,"Проверка","Второе сообщение",time+1),
            app.submarine.core.GroupLine("outgoing",repo.identity.id,"Вы","Моё сообщение",time+2)
        )
        val group=SubGroup(newId(),repo.identity.id,"Группа проверки",setOf(repo.identity.id,peer.id),lines=lines)
        val composer=app.submarine.ui.GroupComposeState()
        try {
            repo.load()
            for(merged in listOf(false,true)) {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity { activity -> activity.setContent { SubmarineTheme(dark=true) {
                        GroupPage(repo,VaultState(groups=listOf(group),peers=listOf(peer),mergeMinuteMessages=merged),
                            group.id,open={},save={},forward={},composer=composer,close={})
                    } } }
                    val threshold=context.resources.displayMetrics.xdpi/25.4f*5f
                    fun gesture(text:String,distance:Float) {
                        val target=checkNotNull(await { it.text?.toString()?.contains(text)==true }) { "Missing message: $text" }
                        val bounds=Rect().also(target::getBoundsInScreen)
                        val x=bounds.exactCenterX()
                        val y=bounds.exactCenterY()
                        val down=android.os.SystemClock.uptimeMillis()
                        fun send(action:Int,position:Float) {
                            val event=android.view.MotionEvent.obtain(down,android.os.SystemClock.uptimeMillis(),action,position,y,0)
                            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
                        }
                        send(android.view.MotionEvent.ACTION_DOWN,x)
                        repeat(8) { step ->
                            send(android.view.MotionEvent.ACTION_MOVE,x+distance*(step+1)/8)
                            Thread.sleep(20)
                        }
                        assertNull("Reply selected before finger released",composer.reply.value)
                        send(android.view.MotionEvent.ACTION_UP,x+distance)
                        instrumentation.waitForIdleSync()
                    }
                    assertNotNull(await { it.text?.toString()?.contains(lines[1].text)==true })
                    Thread.sleep(450)
                    gesture(lines[1].text,threshold/2)
                    assertNull(composer.reply.value)
                    Thread.sleep(250)
                    gesture(lines[1].text,threshold+24)
                    assertEquals(lines[1].id,composer.reply.value?.id)
                    scenario.onActivity { composer.reply.value=null }
                    Thread.sleep(300)
                    gesture(lines[2].text,-threshold-24)
                    assertEquals(lines[2].id,composer.reply.value?.id)
                    scenario.onActivity { composer.reply.value=null }
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun replyPhotoReservesSpaceBeforeItsThumbnailIsAvailable() = runBlocking {
        val context=instrumentation.targetContext
        val root=java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(),"reply-photo-").toFile()
        val repo=Repository(object:ContextWrapper(context){override fun getFilesDir()=root})
        try {
            repo.load()
            val file=root.resolve("photo.png")
            val bitmap=android.graphics.Bitmap.createBitmap(32,32,android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.RED)
            file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
            bitmap.recycle()
            val attachment=repo.importFile(android.net.Uri.fromFile(file)).copy(name="photo.png",mime="image/png")
            val missing=attachment.copy(id=newId(),sha256="0".repeat(64))
            val photo=mutableStateOf<app.submarine.ui.ReplyDraftPhoto?>(app.submarine.ui.ReplyDraftPhoto(repo,repo.identity.id,missing))
            val replyLabel=context.getString(R.string.ui_answer)+attachment.name
            fun labelBounds()=Rect().also(checkNotNull(await { it.text?.toString()==replyLabel })::getBoundsInScreen)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { SubmarineTheme(dark=true) {
                    Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                        app.submarine.ui.ReplyDraftOverlay(attachment.name,true,inline=true,
                            modifier=Modifier.width(310.dp),photo=photo.value,cancel={})
                    }
                } } }
                assertNotNull(await { it.text?.toString()==replyLabel })
                Thread.sleep(450)
                val before=labelBounds()
                assertNull(find { it.contentDescription?.toString()=="Превью фотографии" })
                scenario.onActivity { photo.value=app.submarine.ui.ReplyDraftPhoto(repo,repo.identity.id,attachment) }
                val image=checkNotNull(await { it.contentDescription?.toString()=="Превью фотографии" })
                Thread.sleep(300)
                val thumbnail=Rect().also(image::getBoundsInScreen)
                val after=labelBounds()
                assertEquals("Text moved when the preview loaded",before.left,after.left)
                val close=Rect().also(checkNotNull(await { it.contentDescription?.toString()==context.getString(R.string.ui_cancel_reply) })::getBoundsInScreen)
                val expectedSize=(32*context.resources.displayMetrics.density).toInt()
                assertTrue("Thumbnail must be 32dp tall: $thumbnail",kotlin.math.abs(thumbnail.height()-expectedSize)<=2)
                assertTrue("Thumbnail and close icon must be vertically centered",kotlin.math.abs(thumbnail.centerY()-close.centerY())<=2)
                scenario.onActivity { photo.value=null }
                assertNotNull("Removing the photo should release the reserved space",await { node ->
                    node.text?.toString()==replyLabel && node.refresh() && Rect().also(node::getBoundsInScreen).left<after.left
                })
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun groupAlbumHeaderCanStartReplySwipe() = runBlocking {
        val context=instrumentation.targetContext
        val root=java.nio.file.Files.createTempDirectory(context.cacheDir.toPath(),"album-reply-").toFile()
        val repo=Repository(object:ContextWrapper(context){override fun getFilesDir()=root})
        val peer=Peer("a".repeat(64),"Проверка","")
        val time=System.currentTimeMillis()
        try {
            repo.load()
            val source=root.resolve("album.png")
            val bitmap=android.graphics.Bitmap.createBitmap(180,80,android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(android.graphics.Color.BLUE)
            source.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }
            bitmap.recycle()
            val bytes=source.readBytes()
            val photos=List(2) { index ->
                repo.importFile(android.net.Uri.fromFile(source)).copy(name="photo$index.png",mime="image/png").also {
                    repo.attachmentCache.indexImageHeader(repo.identity.id,it,bytes)
                }
            }
            for(mine in listOf(false,true)) {
                val albumId=newId()
                val author=if(mine) repo.identity.id else peer.id
                val lines=List(2) { index ->
                    app.submarine.core.GroupLine(newId(),author,"Проверка","",time+index,photos[index],
                        album=app.submarine.core.GroupAlbumPart(albumId,index))
                }
                val group=SubGroup(newId(),repo.identity.id,"Проверка альбома",setOf(repo.identity.id,peer.id),lines=lines)
                val chosen=AtomicReference<String?>(null)
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity { activity -> activity.setContent { SubmarineTheme(dark=true) {
                        val motion=androidx.compose.runtime.remember { app.submarine.ui.ReplySwipeMotion(historyManaged=true) }
                        Box(Modifier.fillMaxSize().replySwipeHistory(motion),contentAlignment=Alignment.Center) {
                            app.submarine.ui.AlbumBubble(repo,lines.map { it.asMessage(group) },true,{},{},{},{},mine=mine,
                                swipeReply={ chosen.set(it.base.id) },replyMotion=motion)
                        }
                    } } }
                    val label=context.getString(R.string.ui_album_1_s_photo,2)
                    assertNotNull(await { it.text?.toString()==label })
                    Thread.sleep(600)
                    val node=checkNotNull(await { it.text?.toString()==label })
                    val bounds=Rect().also(node::getBoundsInScreen)
                    val x=bounds.exactCenterX()
                    val y=bounds.exactCenterY()
                    val distance=(context.resources.displayMetrics.xdpi/25.4f*5f+28f)*(if(mine) -1 else 1)
                    val down=android.os.SystemClock.uptimeMillis()
                    fun send(action:Int,position:Float) {
                        val event=android.view.MotionEvent.obtain(down,android.os.SystemClock.uptimeMillis(),action,position,y,0)
                        try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
                    }
                    send(android.view.MotionEvent.ACTION_DOWN,x)
                    repeat(8) { step ->
                        send(android.view.MotionEvent.ACTION_MOVE,x+distance*(step+1)/8)
                        Thread.sleep(25)
                    }
                    assertNull(chosen.get())
                    send(android.view.MotionEvent.ACTION_UP,x+distance)
                    instrumentation.waitForIdleSync()
                    assertEquals(lines.first().id,chosen.get())
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun keyboardKeepsComposerInReachInSavedChatDirectChatAndGroup() = runBlocking {
        val dark=InstrumentationRegistry.getArguments().getString("appearanceTheme")=="dark"
        val app=instrumentation.targetContext
        val root=java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(),"frosted-composer-").toFile()
        val repo=Repository(object:ContextWrapper(app){override fun getFilesDir()=root})
        val peer=Peer("a".repeat(64),"Проверка","")
        val group=SubGroup(newId(),repo.identity.id,"Группа проверки",setOf(repo.identity.id,peer.id))
        try {
            repo.load()
            for (room in listOf("saved","direct","group")) {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    val draft=mutableStateOf("")
                    scenario.onActivity { activity -> activity.setContent { SubmarineTheme(dark=dark) {
                        CompositionLocalProvider(LocalBlurRadius provides 8f) {
                            if(room=="group") {
                                GroupPage(repo,VaultState(groups=listOf(group),themeMode=if(dark) "dark" else "light"),
                                    group.id,open={},save={},forward={},close={})
                            } else {
                                val contact=peer.takeIf { room=="direct" }
                                ChatScreen(repo,contact?.id ?: repo.identity.id,contact,emptyList(),null,draft.value,
                                    {draft.value=it},"",false,emptyList(),false,back={},cancel={},attach={},send={},call={},
                                    exportHistory={},clearHistory={},replySelection={},forwardSelection={},selected=emptySet(),
                                    toggle={},clearSelection={},deleteSelection={},editSelection={},menu={},open={},save={},info={})
                            }
                        }
                    } } }
                    val editor=checkNotNull(await {it.isEditable}) {"Composer missing in $room"}
                    val before=Rect().also(editor::getBoundsInScreen)
                    assertTrue("Cannot focus $room composer",editor.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                    val moved=await { node ->
                        if(!node.isEditable || !node.isFocused) false
                        else Rect().also(node::getBoundsInScreen).bottom < before.bottom-40
                    }
                    assertNotNull("Keyboard did not move the $room composer into the visible area",moved)
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun loudCircleBubblesRiseAcrossTheWholeUpperArc() {
        org.junit.Assume.assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        val bounds=AtomicReference<Rect>()
        val volume=kotlinx.coroutines.flow.MutableStateFlow(0f)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme(colorScheme=darkColorScheme(onSurface=Color.White)) {
                    val microphone=volume.collectAsState()
                    Box(Modifier.fillMaxSize().background(Color.Black),contentAlignment=Alignment.Center) {
                        Box(Modifier.size(250.dp,330.dp).onGloballyPositioned { coordinates ->
                            val origin=coordinates.localToScreen(Offset.Zero)
                            bounds.set(Rect(origin.x.toInt(),origin.y.toInt(),origin.x.toInt()+coordinates.size.width,origin.y.toInt()+coordinates.size.height))
                        }.videoCircleBubbles(enabled=true,circleFraction=.86f,continuous=true,audioReactive=true){microphone.value})
                    }
                }
            } }
            Thread.sleep(450)
            instrumentation.runOnMainSync {
                volume.value=1f
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ volume.value=0f },650)
            }
            val seen=mutableSetOf<Int>()
            repeat(12) {
                if(seen.size==3) return@use
                Thread.sleep(220)
                val area=bounds.get() ?: return@repeat
                val screenshot=instrumentation.uiAutomation.takeScreenshot()
                try {
                    val upper=area.centerY()-area.width()/4
                    for(y in area.top.coerceAtLeast(0) until upper.coerceAtMost(screenshot.height) step 3) {
                        for(x in area.left.coerceAtLeast(0) until area.right.coerceAtMost(screenshot.width) step 3) {
                            val pixel=screenshot.getPixel(x,y)
                            if(android.graphics.Color.red(pixel)>155 && android.graphics.Color.green(pixel)>155 && android.graphics.Color.blue(pixel)>155) {
                                val side=(x-area.left)*3/area.width()
                                seen.add(side)
                            }
                        }
                    }
                } finally { screenshot.recycle() }
            }
            assertEquals(setOf(0,1,2),seen)
        }
    }

    private fun find(matches: (AccessibilityNodeInfo)->Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if(node==null || matches(node)) return node
            for(index in 0 until node.childCount) visit(node.getChild(index))?.let { return it }
            return null
        }
        return visit(instrumentation.uiAutomation.rootInActiveWindow)
    }

    private fun await(matches:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
        repeat(50) { find(matches)?.let { return it }; Thread.sleep(100) }
        return null
    }

    private fun awaitHidden(matches:(AccessibilityNodeInfo)->Boolean) {
        Thread.sleep(250)
        repeat(50) { if(find(matches)==null) return; Thread.sleep(100) }
        fail("UI element stayed visible")
    }
}
