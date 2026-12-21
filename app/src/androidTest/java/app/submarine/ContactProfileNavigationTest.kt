package app.submarine

import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.Invitation
import app.submarine.core.newId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class ContactProfileNavigationTest {
    @Test fun profileShowsOnlyExistingCollectionsAndOpensEachList() = runBlocking {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        assumeTrue(InstrumentationRegistry.getArguments().getString("contactProfileDeviceTest")=="true")
        val app=instrumentation.targetContext.applicationContext as SubmarineApp
        check(app.packageName.endsWith(".audit3101") || app.packageName.endsWith(".conversationtest"))
        val repo=app.repository
        val id=newId().replace("-","")+newId().replace("-","")
        val name="Profile test contact"
        val pinned="Pinned test message"
        val bookmark="Bookmarked test message"
        fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
            if(node==null) return null
            val text=node.text?.toString()
            if(text==label || node.contentDescription?.toString()==label || text?.startsWith("$label,")==true) return node
            for(index in 0 until node.childCount) find(node.getChild(index),label)?.let { return it }
            return null
        }
        fun await(label:String):AccessibilityNodeInfo {
            repeat(60) {
                find(instrumentation.uiAutomation.rootInActiveWindow,label)?.let { return it }
                SystemClock.sleep(100)
            }
            error("Missing control: $label")
        }
        fun tap(label:String) {
            val control=generateSequence(await(label)) { it.parent }.first { it.isClickable }
            assertTrue(control.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        val close=app.getString(R.string.ui_close)
        val closeList=app.getString(R.string.ui_close_the_list)
        val profileTitle=app.getString(R.string.ui_contact_information)
        val pins=app.getString(R.string.ui_fixtures)
        val bookmarks=app.getString(R.string.contact_profile_bookmarks)
        ActivityScenario.launch(MainActivity::class.java).use {
            withTimeout(10_000) { repo.ready.first { it } }
            try {
                repo.addPeer(Invitation(fingerprint=id,name=name,hosts=listOf("127.0.0.1")),"127.0.0.1")
                repo.send(id,pinned)
                repo.send(id,bookmark)
                val pinId=repo.state.value.events.last { it.chatId==id && it.text==pinned }.id
                val bookmarkId=repo.state.value.events.last { it.chatId==id && it.text==bookmark }.id

                tap(name)
                await(pinned)
                tap(name)
                await(profileTitle)
                assertNull(find(instrumentation.uiAutomation.rootInActiveWindow,pins))
                assertNull(find(instrumentation.uiAutomation.rootInActiveWindow,bookmarks))
                tap(close)

                repo.pinMessage(id,pinId,true)
                repo.favoriteMessage(id,bookmarkId,true)
                await(pinned)
                tap(name)
                await(profileTitle)
                tap(pins)
                await(closeList)
                await(pinned)
                assertNull(find(instrumentation.uiAutomation.rootInActiveWindow,bookmark))
                tap(closeList)

                tap(name)
                await(profileTitle)
                tap(bookmarks)
                await(closeList)
                await(bookmark)
                assertNull(find(instrumentation.uiAutomation.rootInActiveWindow,pinned))
                tap(closeList)
            } finally {
                repo.removePeer(id,history=true)
            }
        }
    }
}
