package app.submarine

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Surface
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.paletteGlassColor
import app.submarine.ui.UnreadCardWater
import app.submarine.ui.UnreadWaterMotion
import app.submarine.ui.rememberUnreadWaterMotion
import app.submarine.ui.unreadWaterTilt
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ContactRowAppearanceTest {
    @Test fun accelerationTiltsWaterInScreenCoordinates() {
        assertEquals(1f,unreadWaterTilt(5f,0f,Surface.ROTATION_0),.001f)
        assertEquals(.5f,unreadWaterTilt(0f,-2.25f,Surface.ROTATION_90),.001f)
        assertEquals(-.5f,unreadWaterTilt(2.25f,0f,Surface.ROTATION_180),.001f)
        assertEquals(.5f,unreadWaterTilt(0f,2.25f,Surface.ROTATION_270),.001f)
        assertEquals(0f,unreadWaterTilt(0f,9f,Surface.ROTATION_0),.001f)
    }

    @Test fun foregroundWaterFollowsTheDeviceAccelerometer() {
        val active=mutableStateOf(false)
        val sampled=CountDownLatch(1)
        lateinit var motion:UnreadWaterMotion
        lateinit var manager:SensorManager
        lateinit var listener:SensorEventListener
        var actualTilt=0f
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                manager=activity.getSystemService(SensorManager::class.java)
                val accelerometer=checkNotNull(manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER))
                listener=object:SensorEventListener {
                    override fun onAccuracyChanged(sensor:Sensor?,accuracy:Int)=Unit
                    override fun onSensorChanged(event:SensorEvent) {
                        if(sampled.count==0L) return
                        actualTilt=unreadWaterTilt(event.values[0],event.values[1],activity.display?.rotation ?: Surface.ROTATION_0)
                        sampled.countDown()
                    }
                }
                assertTrue(manager.registerListener(listener,accelerometer,SensorManager.SENSOR_DELAY_GAME))
                activity.setContent { motion=rememberUnreadWaterMotion(active.value) }
            }
            try {
                assertTrue("The phone should report accelerometer data",sampled.await(3,TimeUnit.SECONDS))
                scenario.onActivity {
                    val opposite=if(actualTilt>=0f) -1f else 1f
                    repeat(40) { motion.advance(.033f,opposite) }
                    active.value=true
                }
                Thread.sleep(1500)
                scenario.onActivity { assertEquals(actualTilt,motion.frame.tilt,.35f) }
            } finally { manager.unregisterListener(listener) }
        }
    }

    @Test fun unreadWaterFillsTwoThirdsTiltsAndDrains() {
        val filled=mutableStateOf(false)
        val motion=UnreadWaterMotion()
        var left=0
        var top=0
        var width=0
        var height=0
        val base=Color(0xFF20252B)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                val view=LocalView.current
                Box(Modifier.padding(start=12.dp,top=72.dp).size(260.dp,130.dp).background(base).onGloballyPositioned {
                    val bounds=it.boundsInWindow()
                    val screen=IntArray(2).also(view::getLocationOnScreen)
                    val window=IntArray(2).also(view::getLocationInWindow)
                    left=bounds.left.toInt()+screen[0]-window[0]
                    top=bounds.top.toInt()+screen[1]-window[1]
                    width=bounds.width.toInt()
                    height=bounds.height.toInt()
                }) {
                    UnreadCardWater(motion,filled.value,0,Color.Cyan,Modifier.matchParentSize())
                }
            } }
            val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
            fun sample(x:Float,y:Float):Int {
                val screenshot=checkNotNull(automation.takeScreenshot())
                return try { screenshot.getPixel(left+(width*x).toInt(),top+(height*y).toInt()) }
                finally { screenshot.recycle() }
            }
            Thread.sleep(250)
            val dry=sample(.5f,.8f)
            scenario.onActivity { filled.value=true }
            Thread.sleep(680)
            assertEquals(dry,sample(.5f,.12f))
            assertTrue(dry!=sample(.5f,.8f))
            val rightEdgeUp=unreadWaterTilt(4.5f,0f,Surface.ROTATION_0)
            scenario.onActivity { repeat(40) { motion.advance(.033f,rightEdgeUp) } }
            Thread.sleep(220)
            assertTrue(motion.frame.tilt>.5f)
            assertTrue(dry!=sample(.15f,.34f))
            assertEquals(dry,sample(.85f,.34f))
            scenario.onActivity { filled.value=false }
            Thread.sleep(460)
            assertEquals(dry,sample(.5f,.8f))
        }
    }

    @Test fun switchingBackgroundPreservesCompactContactContent() {
        val backgroundsEnabled = mutableStateOf(false)
        val background = 0xfffcf4fa.toInt()
        val card = 0xff38516b.toInt()
        var sampleX = 0
        var sampleY = 0
        var height = 0f
        var cardTint = card
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    MaterialTheme(colorScheme = lightColorScheme(surfaceContainer = Color(card))) {
                        val view = LocalView.current
                        cardTint = paletteGlassColor(Color(card)).toArgb()
                        Box(Modifier.fillMaxSize().background(Color(background))) {
                            Box(Modifier.onGloballyPositioned {
                                val bounds = it.boundsInWindow()
                                val screen = IntArray(2).also(view::getLocationOnScreen)
                                val window = IntArray(2).also(view::getLocationInWindow)
                                sampleX = (bounds.right - bounds.width * .15f).toInt() + screen[0] - window[0]
                                sampleY = bounds.center.y.toInt() + screen[1] - window[1]
                                height = bounds.height
                            }) {
                                ChatRow("Контакт", "Последнее сообщение", saved = false, online = false,
                                    compact = true, opacity = 1f, showBackground = backgroundsEnabled.value) {}
                            }
                        }
                    }
                }
            }
            val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
            fun sample(): Pair<Int, Float> {
                var coordinates = Triple(0, 0, 0f)
                scenario.onActivity { coordinates = Triple(sampleX, sampleY, height) }
                val screenshot = checkNotNull(automation.takeScreenshot())
                return try {
                    screenshot.getPixel(coordinates.first, coordinates.second) to coordinates.third
                } finally {
                    screenshot.recycle()
                }
            }
            fun assertColorNear(expected: Int, actual: Int) {
                for (offset in listOf(0, 8, 16)) {
                    val expectedChannel = (expected ushr offset) and 255
                    val actualChannel = (actual ushr offset) and 255
                    assertTrue("Expected ${expected.toUInt().toString(16)}, got ${actual.toUInt().toString(16)}",
                        abs(expectedChannel - actualChannel) <= 16)
                }
            }
            Thread.sleep(450)
            val hidden = sample()
            assertColorNear(background, hidden.first)
            scenario.onActivity { backgroundsEnabled.value = true }
            Thread.sleep(450)
            val editing = sample()
            assertColorNear(cardTint, editing.first)
            assertTrue(editing.second > hidden.second)
            scenario.onActivity { backgroundsEnabled.value = false }
            Thread.sleep(450)
            val hiddenAgain = sample()
            assertColorNear(background, hiddenAgain.first)
            assertEquals(hidden.second, hiddenAgain.second)
        }
    }
}
