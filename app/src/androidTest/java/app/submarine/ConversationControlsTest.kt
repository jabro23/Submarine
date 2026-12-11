package app.submarine

import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.data.Repository
import app.submarine.ui.ConversationJumpButtons
import app.submarine.ui.LocalBlurRadius
import app.submarine.ui.RecordingModeChange
import app.submarine.ui.RecordingModeNotice
import app.submarine.ui.VoiceRecordButton
import app.submarine.ui.captureScrolledBackdrop
import app.submarine.ui.rememberScrolledBackdrop
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ConversationControlsTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private val automation=instrumentation.uiAutomation

    private fun control(label:String):AccessibilityNodeInfo {
        fun find(node:AccessibilityNodeInfo?):AccessibilityNodeInfo? {
            if(node==null || node.contentDescription?.toString()==label) return node
            return (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it)) }
        }
        repeat(30) {
            if(Build.VERSION.SDK_INT>=33) automation.clearCache()
            find(automation.rootInActiveWindow)?.let { return it }
            SystemClock.sleep(30)
        }
        error("Control not found: $label")
    }

    @Test fun reactionsMoveThroughIntermediatePositionsWhenArrowToggles() {
        org.junit.Assume.assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        val latest=mutableStateOf(false)
        val jumps=AtomicInteger()
        val label=instrumentation.targetContext.getString(R.string.unread_reactions_button,2)
        fun top()=Rect().also(control(label)::getBoundsInScreen).top
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    Box(Modifier.fillMaxSize().padding(40.dp),contentAlignment=Alignment.BottomEnd) {
                        ConversationJumpButtons(latest.value,0,compact=true,reactionCount=2,showReactions=true,
                            reactionsEnabled=true,jumpToReaction={jumps.incrementAndGet()},jumpToLatest={})
                    }
                }
            } }
            SystemClock.sleep(350)
            val low=top()
            scenario.onActivity { latest.value=true }
            SystemClock.sleep(85)
            val rising=top()
            SystemClock.sleep(240)
            val high=top()
            assertTrue("Expected intermediate position while rising",rising in (high+2)..(low-2))
            val arrow=Rect().also(control("К последним сообщениям")::getBoundsInScreen)
            assertEquals(arrow.width(),arrow.height())
            scenario.onActivity { latest.value=false }
            SystemClock.sleep(85)
            val falling=top()
            SystemClock.sleep(240)
            assertTrue("Expected intermediate position while falling",falling in (high+2)..(low-2))
            assertEquals(low,top())
            val bounds=Rect().also(control(label)::getBoundsInScreen)
            val down=SystemClock.uptimeMillis()
            for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                val touch=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,bounds.exactCenterX(),bounds.exactCenterY(),0)
                try { instrumentation.sendPointerSync(touch) } finally { touch.recycle() }
            }
            instrumentation.waitForIdleSync()
            assertEquals(1,jumps.get())
        }
    }

    @Test fun recordingModeNoticeSamplesTheLiveConversationLayer() {
        val context=instrumentation.targetContext
        val directory=File(context.cacheDir,"mode-notice-test").apply { mkdirs() }
        val repository=Repository(object:android.content.ContextWrapper(context) {
            override fun getFilesDir()=directory
        })
        runBlocking {
            repository.load()
            repository.lastVideoMode(false)
            repository.tapSwitchRecordingMode(true)
        }
        val historyColor=mutableStateOf(Color.Red)
        val mode=mutableStateOf<RecordingModeChange?>(null)
        val bounds=AtomicReference<Rect>()
        val density=context.resources.displayMetrics.density
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme(colorScheme=lightColorScheme(primaryContainer=Color(0xFF606060))) {
                        val history=rememberScrolledBackdrop(true)
                        CompositionLocalProvider(LocalBlurRadius provides 16f) {
                            Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) {
                                Box(Modifier.fillMaxSize().captureScrolledBackdrop(history).background(historyColor.value))
                                VoiceRecordButton(repository,true,true,false,{}, {},0.dp,56.dp,
                                    onModeChanged={ mode.value=RecordingModeChange(it) },onRecording={})
                                RecordingModeNotice(mode.value,radioActive=false,history,Modifier.align(Alignment.TopEnd).padding(top=120.dp,end=28.dp)
                                    .onGloballyPositioned {
                                        val p=it.localToScreen(Offset.Zero)
                                        bounds.set(Rect(p.x.toInt(),p.y.toInt(),p.x.toInt()+it.size.width,p.y.toInt()+it.size.height))
                                    },cancelRadio={})
                            }
                        }
                    }
                } }
                val button=control(context.getString(R.string.ui_voice_message))
                assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                fun pixel():Int {
                    val image=checkNotNull(automation.takeScreenshot())
                    try {
                        val notice=checkNotNull(bounds.get())
                        return image.getPixel(notice.right-(11*density).toInt(),notice.bottom-(30*density).toInt())
                    } finally { image.recycle() }
                }
                SystemClock.sleep(360)
                val red=pixel()
                scenario.onActivity { historyColor.value=Color.Blue }
                SystemClock.sleep(130)
                val blue=pixel()
                assertTrue("Both frames should contain the translucent notice",red!=android.graphics.Color.RED && blue!=android.graphics.Color.BLUE)
                assertTrue("The notice should sample both live colors: ${red.toUInt().toString(16)}, ${blue.toUInt().toString(16)}",
                    android.graphics.Color.red(red)>android.graphics.Color.red(blue)+25 &&
                        android.graphics.Color.blue(blue)>android.graphics.Color.blue(red)+25)
            }
        } finally { directory.deleteRecursively() }
    }
}
