package app.submarine

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.data.ProfileSession
import app.submarine.ui.ProfileSignOutDialog
import app.submarine.ui.SubmarineTheme
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class ProfileSignOutTest {
    @Test fun signingOutPausesReceptionAndPreservesTheCurrentProfile() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val app=instrumentation.targetContext.applicationContext as SubmarineApp
        org.junit.Assume.assumeTrue(app.packageName=="app.submarine.audit" && !app.profileSession.signedOut.value)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val until=SystemClock.elapsedRealtime()+10_000L
            while(!app.repository.ready.value && SystemClock.elapsedRealtime()<until) Thread.sleep(100)
            assertTrue(app.repository.ready.value)
            val identity=app.repository.identity.id
            val contacts=app.repository.state.value.peers.map { it.id }
            try {
                scenario.onActivity { app.signOutOfProfile() }
                assertTrue(ProfileSession(app).signedOut.value)
                assertFalse(BackgroundConnection.visible)
                assertFalse(BackgroundConnection.active.value)
                assertTrue(MessageNotifications.protected(app))
                scenario.onActivity { app.resumeProfile() }
                assertFalse(ProfileSession(app).signedOut.value)
                assertEquals(identity,app.repository.identity.id)
                assertEquals(contacts,app.repository.state.value.peers.map { it.id })
            } finally {
                if(app.profileSession.signedOut.value) scenario.onActivity { app.resumeProfile() }
            }
        }
    }

    @Test fun explicitSignOutSurvivesReopeningTheSession() {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val context=object:ContextWrapper(app) {
            override fun getSharedPreferences(name:String,mode:Int)=super.getSharedPreferences("test-$name",mode)
        }
        val prefs=context.getSharedPreferences("profile-session",Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
        try {
            val session=ProfileSession(context)
            assertFalse(session.signedOut.value)
            session.setSignedOut(true)
            assertTrue(ProfileSession(context).signedOut.value)
            session.setSignedOut(false)
            assertFalse(ProfileSession(context).signedOut.value)
        } finally { prefs.edit().clear().commit() }
    }

    @Test fun confirmationRequiresTheCountdownAndCanBeCancelled() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val app=instrumentation.targetContext
        val dismissed=AtomicBoolean(false)
        val confirmed=AtomicBoolean(false)
        fun find(node:AccessibilityNodeInfo?,labels:Set<String>):AccessibilityNodeInfo? {
            if(node==null || node.text?.toString() in labels) return node
            return (0 until node.childCount).firstNotNullOfOrNull { find(node.getChild(it),labels) }
        }
        fun await(labels:Set<String>,timeout:Long):AccessibilityNodeInfo {
            val until=SystemClock.elapsedRealtime()+timeout
            while(SystemClock.elapsedRealtime()<until) {
                val automation=instrumentation.uiAutomation
                if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
                find(automation.rootInActiveWindow,labels)?.let { return it }
                Thread.sleep(60)
            }
            error("Missing profile action")
        }
        fun click(node:AccessibilityNodeInfo) {
            var button=node
            while(!button.isClickable) button=checkNotNull(button.parent)
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        fun tap(node:AccessibilityNodeInfo) {
            val bounds=Rect().also(node::getBoundsInScreen)
            val down=SystemClock.uptimeMillis()
            for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                val touch=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,
                    bounds.exactCenterX(),bounds.exactCenterY(),0)
                try {
                    touch.source=InputDevice.SOURCE_TOUCHSCREEN
                    assertTrue(instrumentation.uiAutomation.injectInputEvent(touch,true))
                } finally { touch.recycle() }
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val generation=mutableStateOf(0)
            scenario.onActivity { activity ->
                activity.setContent { SubmarineTheme {
                    key(generation.value) {
                        ProfileSignOutDialog(close={dismissed.set(true)},signOut={confirmed.set(true)})
                    }
                } }
            }
            val countdown=(1..5).map { app.getString(R.string.profile_sign_out_countdown,it) }.toSet()
            tap(await(countdown,2_500))
            instrumentation.waitForIdleSync()
            assertFalse(confirmed.get())
            assertFalse(dismissed.get())
            click(await(setOf(app.getString(R.string.ui_cancel)),1_500))
            instrumentation.waitForIdleSync()
            Thread.sleep(400)
            assertTrue(dismissed.get())
            assertFalse(confirmed.get())
            scenario.onActivity { generation.value++ }
            click(await(setOf(app.getString(R.string.profile_sign_out)),7_000))
            instrumentation.waitForIdleSync()
            Thread.sleep(400)
            assertTrue(confirmed.get())
        }
    }
}
