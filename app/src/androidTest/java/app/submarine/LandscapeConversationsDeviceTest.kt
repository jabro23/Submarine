package app.submarine

import android.app.UiAutomation

import android.content.ContextWrapper
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.submarine.core.newId
import app.submarine.core.GlassStyle
import app.submarine.data.Repository
import app.submarine.net.Identity
import app.submarine.ui.SubmarineTheme
import app.submarine.ui.panelBackdropPass
import app.submarine.ui.supportsLiquidGlass
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.KeyStore

class LandscapeConversationsDeviceTest {
    @Test fun roundedExtraGlassUsesRuntimeShader() {
        assumeTrue(supportsLiquidGlass)
        val pass=panelBackdropPass(Size(320f,90f),pixelsPerDp=2f,blurPixels=12f,
            style=GlassStyle.EXTRA,cornerRadius=45f)
        assertFalse("Rounded Extra glass must use the runtime lens",pass.effect is BlurEffect)
    }

    @Test fun opensChatAndGroupBesideContactsAndKeepsGroupOnRotation() = runBlocking {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val context=instrumentation.targetContext
        val automation=instrumentation.uiAutomation
        val displays=checkNotNull(context.getSystemService(DisplayManager::class.java))
        val display=checkNotNull(displays.getDisplay(Display.DEFAULT_DISPLAY))
        val initialRotation=display.rotation
        val autoRotation=Settings.System.getInt(context.contentResolver,Settings.System.ACCELEROMETER_ROTATION,0)==1
        val root=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"landscape-").toFile()
        val aliases=mutableListOf<String>()
        val monitor=ActivityLifecycleMonitorRegistry.getInstance()
        var fixture:ActivityLifecycleCallback?=null
        suspend fun client(name:String):Repository {
            val directory=File(root,name).apply { mkdir() }
            val alias="landscape-${newId()}".also(aliases::add)
            return Repository(object:ContextWrapper(context) {
                override fun getFilesDir()=directory
                override fun getDatabasePath(name:String)=File(directory,name)
            },Identity(alias)).also {
                it.load()
                it.finishProfile(name,"",null)
                it.configureDisk("app:/landscape-${newId()}","https://disk.yandex.ru/d/landscape-fixture")
            }
        }
        fun positions(label:String):List<Rect> {
            val nodes=automation.rootInActiveWindow ?: return emptyList()
            return textPositions(nodes,label)
        }
        fun await(description:String,condition:()->Boolean) {
            val deadline=SystemClock.uptimeMillis()+12_000
            while(SystemClock.uptimeMillis()<deadline) {
                if(condition()) return
                SystemClock.sleep(120)
            }
            assertTrue(description,condition())
        }
        fun portraitGroupVisible():Boolean {
            if(display.rotation!=Surface.ROTATION_0) return false
            var visible=false
            instrumentation.runOnMainSync {
                visible=WindowInspector.getGlobalWindowViews().any { window ->
                    val type=(window.layoutParams as? WindowManager.LayoutParams)?.type
                    type==WindowManager.LayoutParams.TYPE_APPLICATION && window.isShown && window.width>0
                }
            }
            return visible
        }
        fun tap(bounds:Rect) {
            val start=SystemClock.uptimeMillis()
            for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                val event=MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,
                    bounds.exactCenterX(),bounds.exactCenterY(),0)
                try {
                    event.source=InputDevice.SOURCE_TOUCHSCREEN
                    assertTrue(automation.injectInputEvent(event,true))
                } finally { event.recycle() }
            }
        }
        try {
            val owner=client("Landscape owner")
            val contact=client("Landscape contact")
            val groupName="Landscape group"
            val contactName=contact.state.value.name
            owner.addPeer(owner.parseInvitation(contact.invitation()),"")
            owner.createGroup(groupName,setOf(contact.identity.id))
            // Keep the group name exclusive to the group UI, away from the invitation card in the private chat.
            owner.clearHistory(contact.identity.id)
            val requested=mutableStateOf<String?>(contact.identity.id)
            // Android can recreate the Activity on a display change. Reattach the same fixture.
            val attachFixture=ActivityLifecycleCallback { activity,stage ->
                if(activity is MainActivity && stage==Stage.CREATED) {
                    activity.setContent {
                        SubmarineTheme {
                            Submarine(owner,(activity.application as SubmarineApp).transport,requested.value,null,
                                invitationHandled={},handledChat={requested.value=null})
                        }
                    }
                }
            }
            fixture=attachFixture
            instrumentation.runOnMainSync { monitor.addLifecycleCallback(attachFixture) }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                assertTrue(automation.setRotation(UiAutomation.ROTATION_FREEZE_90))
                var middle=0
                await("Tablet is in landscape") {
                    val size=Point().also(display::getRealSize)
                    middle=if(size.x>size.y) size.x/2 else 0
                    middle>0
                }
                await("The contact is visible on the left and the private chat is on the right") {
                    val bounds=positions(contactName)
                    bounds.any { it.centerX()<middle } && bounds.any { it.centerX()>middle }
                }
                // Let the initial entrance settle before comparing titles during conversation switches.
                SystemClock.sleep(250)
                val chatHeader=positions(contactName).first { it.centerX()>middle }
                val groupCard=positions(groupName).first { it.centerX()<middle }
                tap(groupCard)
                await("Tapping a group opens it on the right and keeps the contact list on the left") {
                    positions(groupName).any { it.centerX()>middle } && positions(contactName).any { it.centerX()<middle }
                }
                assertSameHeaderPosition(chatHeader,positions(groupName).first { it.centerX()>middle })
                assertSameHeaderPosition(groupCard,positions(groupName).first { it.centerX()<middle })
                val contactCard=positions(contactName).first { it.centerX()<middle }
                tap(contactCard)
                await("Tapping the contact returns to its chat in the right pane") {
                    positions(contactName).any { it.centerX()>middle } && positions(groupName).none { it.centerX()>middle }
                }
                assertSameHeaderPosition(chatHeader,positions(contactName).first { it.centerX()>middle })
                tap(positions(groupName).first { it.centerX()<middle })
                await("The group reopened in the right pane") { positions(groupName).any { it.centerX()>middle } }
                val groupBack=positions(context.getString(R.string.ui_get_back)).maxBy { it.centerX() }
                tap(positions(context.getString(R.string.ui_settings)).first { it.centerX()<middle })
                await("Settings cover the conversation and remove its accessibility actions") {
                    positions(context.getString(R.string.settings_back_to_messages)).any { it.centerX()<middle } &&
                        positions(groupName).none { it.centerX()>middle }
                }
                tap(groupBack)
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                await("The group remains selected after a blocked tap and closing settings") {
                    positions(groupName).any { it.centerX()>middle } && positions(contactName).any { it.centerX()<middle }
                }
                assertTrue(automation.setRotation(UiAutomation.ROTATION_FREEZE_0))
                await("The group stays open after rotating to portrait",::portraitGroupVisible)
                assertTrue(automation.setRotation(UiAutomation.ROTATION_FREEZE_90))
                await("Landscape layout restores the selected group beside the contact list") {
                    positions(groupName).any { it.centerX()>middle } && positions(contactName).any { it.centerX()<middle }
                }
            }
        } finally {
            fixture?.let { callback -> instrumentation.runOnMainSync { monitor.removeLifecycleCallback(callback) } }
            automation.setRotation(initialRotation)
            if(autoRotation) automation.setRotation(UiAutomation.ROTATION_UNFREEZE)
            check(root.canonicalFile.parentFile==context.cacheDir.canonicalFile)
            root.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); aliases.forEach(::deleteEntry) }
        }
    }

    private fun assertSameHeaderPosition(expected:Rect,actual:Rect) {
        assertTrue("Header moved from ${expected.left},${expected.top} to ${actual.left},${actual.top}",
            kotlin.math.abs(expected.left-actual.left)<=2 && kotlin.math.abs(expected.top-actual.top)<=2)
    }

    private fun textPositions(node:AccessibilityNodeInfo,label:String):List<Rect> = buildList {
        val text=node.text?.toString()
        if(node.isVisibleToUser && (text==label || text?.startsWith("$label, ")==true || node.contentDescription?.toString()==label)) {
            add(Rect().also(node::getBoundsInScreen))
        }
        for(index in 0 until node.childCount) {
            node.getChild(index)?.let { addAll(textPositions(it,label)) }
        }
    }
}
