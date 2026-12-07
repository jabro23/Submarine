package app.submarine

import android.content.ContextWrapper
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.DirectTransport
import app.submarine.net.YandexAccount
import app.submarine.ui.EmojiHistory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.File

class ChatInteractionTest {
    @Test fun diskSignInNoticeOpensQuickSetupFromAnOutgoingChat() = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext
        assumeFalse(YandexAccount(app).isSignedIn())
        val storage=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"disk-sign-in-").toFile()
        val context=object:ContextWrapper(app) { override fun getFilesDir()=storage }
        val repo=Repository(context)
        val transport=DirectTransport(repo,listenPort=0)
        fun find(node:AccessibilityNodeInfo?,predicate:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
            if(node==null || predicate(node)) return node
            for(index in 0 until node.childCount) find(node.getChild(index),predicate)?.let { return it }
            return null
        }
        fun await(predicate:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo {
            repeat(80) {
                if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                find(ins.uiAutomation.rootInActiveWindow,predicate)?.let { return it }
                SystemClock.sleep(100)
            }
            error("Expected screen element did not appear")
        }
        fun click(node:AccessibilityNodeInfo) {
            val button=generateSequence(node) { it.parent }.first { it.isClickable }
            assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        try {
            repo.load()
            repo.finishProfile("Fixture","",null)
            repo.checkUpdatesOnLaunch(false)
            val contact=Invitation(fingerprint=newId(),name="Sign-in fixture",hosts=listOf("127.0.0.1"),port=1)
            repo.addPeer(contact,"127.0.0.1")
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    Submarine(repo,transport,contact.fingerprint,null,{},{})
                } }
                val editor=await { it.isEditable }
                assertTrue(editor.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,"Local test message")
                }))
                val send=app.getString(R.string.ui_send)
                click(await { it.contentDescription?.toString()?.startsWith(send)==true && it.isEnabled })
                val signIn=app.getString(R.string.disk_sign_in_open_action)
                click(await { it.text?.toString()==signIn })
                val quickSetup=app.getString(R.string.ui_quick_setup)
                await { it.text?.toString()==quickSetup }
                assertEquals(1,repo.state.value.outbox.size)
            }
        } finally {
            transport.stop()
            check(storage.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            storage.deleteRecursively()
        }
    }

    @Test fun emojiHistoryRemembersRecentAndFrequent() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "emoji-test-${newId()}"
        val context = object : ContextWrapper(app) { override fun getSharedPreferences(ignored: String,mode: Int) = app.getSharedPreferences(name,mode) }
        try {
            val history = EmojiHistory(context)
            history.used("😀"); history.used("😀"); history.used("🌊")
            val restored = EmojiHistory(context)
            assertEquals(listOf("🌊","😀"),restored.recent())
            assertEquals("😀",restored.frequent().first())
        } finally { app.deleteSharedPreferences(name) }
    }

    @Test fun incomingPreservesHistoryAndOutgoingReturnsToBottom() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val root = File(app.cacheDir,"chat-scroll-${newId()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getFilesDir() = root }
        fun find(node: AccessibilityNodeInfo?,predicate: (AccessibilityNodeInfo)->Boolean): AccessibilityNodeInfo? {
            if(node == null) return null
            if(predicate(node)) return node
            for(index in 0 until node.childCount) find(node.getChild(index),predicate)?.let { return it }
            return null
        }
        fun scrollBack(node: AccessibilityNodeInfo) {
            val bounds = android.graphics.Rect(); node.getBoundsInScreen(bounds)
            val started = android.os.SystemClock.uptimeMillis()
            val x = bounds.centerX().toFloat()
            val firstY = bounds.top + bounds.height()*0.25f
            val lastY = bounds.top + bounds.height()*0.8f
            for(step in 0..20) {
                val action = if(step == 0) android.view.MotionEvent.ACTION_DOWN else if(step == 20) android.view.MotionEvent.ACTION_UP else android.view.MotionEvent.ACTION_MOVE
                val event = android.view.MotionEvent.obtain(started,android.os.SystemClock.uptimeMillis(),action,x,firstY+(lastY-firstY)*step/20,0)
                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
                instrumentation.uiAutomation.injectInputEvent(event,true); event.recycle()
                Thread.sleep(16)
            }
            Thread.sleep(400)
        }
        fun text(value: String) = find(instrumentation.uiAutomation.rootInActiveWindow) { it.text?.toString()?.contains(value) == true }
        fun waitFor(value: String) {
            repeat(30) { if(text(value) != null) return; Thread.sleep(100) }
            fail("Missing UI text: $value")
        }
        try {
            val repo = Repository(context); repo.load()
            fun message(label: String,author: String = "peer") = Message(Event(chatId = "peer",origin = author,text = label),label,false,false,true,false)
            val history = mutableStateOf((0..59).map { message("Fixture message $it") })
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        ChatScreen(repo = repo,chat = "peer",peer = null,messages = history.value,link = null,draft = "",onDraft = {},quote = "",editing = false,files = emptyList(),busy = false,
                            back = {},cancel = {},attach = {},send = {},call = {},exportHistory = {},clearHistory = {},replySelection = {},forwardSelection = {},selected = emptySet(),toggle = {},clearSelection = {},deleteSelection = {},editSelection = {},menu = {},open = {},save = {},info = {})
                    }
                } }
                waitFor("Fixture message 59")
                instrumentation.runOnMainSync { history.value += message("Incoming at bottom") }
                waitFor("Incoming at bottom")
                repeat(4) {
                    val scroll = find(instrumentation.uiAutomation.rootInActiveWindow) { it.isScrollable && it.className?.toString()?.contains("EditText") != true }
                    assertNotNull(scroll); scrollBack(scroll!!)
                }
                assertNull(text("Incoming at bottom"))
                instrumentation.runOnMainSync { history.value += message("Incoming while reading") }
                waitFor("К новым")
                assertNull(text("Incoming while reading"))
                val label = text("К новым")!!
                var button = label
                while(!button.isClickable && button.parent != null) button = button.parent
                assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                waitFor("Incoming while reading")
                repeat(3) {
                    scrollBack(find(instrumentation.uiAutomation.rootInActiveWindow) { it.isScrollable && it.className?.toString()?.contains("EditText") != true }!!)
                }
                instrumentation.runOnMainSync { history.value += message("Own sent message",repo.identity.id) }
                waitFor("Own sent message")
                instrumentation.runOnMainSync { history.value = history.value.map { it.copy(delivered = true,read = true) } }
                Thread.sleep(1500)
                waitFor("Own sent message")
            }
        } finally { check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile); root.deleteRecursively() }
    }
}
