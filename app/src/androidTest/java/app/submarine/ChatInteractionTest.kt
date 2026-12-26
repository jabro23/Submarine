package app.submarine

import android.content.ContextWrapper
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.DirectTransport
import app.submarine.net.ATTACHMENT_BYTES_SENT
import app.submarine.net.Identity
import app.submarine.net.YandexAccount
import app.submarine.ui.EmojiHistory
import app.submarine.ui.AttachmentSending
import app.submarine.ui.AttachmentWithSending
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.File

class ChatInteractionTest {
    @Test fun onlyAnEditorPressHighlightsTheWholeComposer() = runBlocking {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val app=instrumentation.targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"composer-press-").toFile()
        val alias="composer-press-${newId()}"
        val repo=Repository(object:ContextWrapper(app) {
            override fun getFilesDir()=root
            override fun getDatabasePath(name:String)=File(root,name)
        },Identity(alias))
        fun find(node:AccessibilityNodeInfo?,predicate:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
            if(node==null || predicate(node)) return node
            for(index in 0 until node.childCount) find(node.getChild(index),predicate)?.let { return it }
            return null
        }
        fun bounds(predicate:(AccessibilityNodeInfo)->Boolean):Rect {
            repeat(50) {
                find(instrumentation.uiAutomation.rootInActiveWindow,predicate)?.let {
                    return Rect().also(it::getBoundsInScreen)
                }
                Thread.sleep(100)
            }
            throw AssertionError("Composer control is missing")
        }
        fun brightness(x:Int,y:Int):Int {
            val image=checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try {
                val color=image.getPixel(x,y)
                return (android.graphics.Color.red(color)+android.graphics.Color.green(color)+android.graphics.Color.blue(color))/3
            } finally { image.recycle() }
        }
        try {
            repo.load()
            repo.conversationChrome(ConversationChrome.FLOATING)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme(colorScheme=androidx.compose.material3.darkColorScheme()) {
                        Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                            MessageComposer(chat="fixture",draft="Draft",onDraft={},editing=false,quote="",files=emptyList(),
                                busy=false,cancel={},attach={},send={},repo=repo,panelOpacity=1f)
                        }
                    }
                } }
                val editor=bounds { it.isEditable }
                val sendLabel=app.getString(R.string.ui_send)
                val emojiLabel=app.getString(R.string.ui_choose_an_emoji)
                val attachLabel=app.getString(R.string.ui_attach_a_photo_gif_or_file)
                val sampleX=editor.right-editor.width()/5
                val sampleY=editor.bottom-editor.height()/5
                fun pressDelta(target:Rect):Int {
                    Thread.sleep(350)
                    val baseline=brightness(sampleX,sampleY)
                    val start=SystemClock.uptimeMillis()
                    fun event(action:Int) {
                        val motion=MotionEvent.obtain(start,SystemClock.uptimeMillis(),action,
                            target.centerX().toFloat(),target.centerY().toFloat(),0)
                        motion.source=InputDevice.SOURCE_TOUCHSCREEN
                        try { assertTrue(instrumentation.uiAutomation.injectInputEvent(motion,true)) }
                        finally { motion.recycle() }
                    }
                    event(MotionEvent.ACTION_DOWN)
                    return try {
                        Thread.sleep(45)
                        List(3) { brightness(sampleX,sampleY)-baseline }.max()
                    } finally { event(MotionEvent.ACTION_CANCEL) }
                }
                for(label in listOf(sendLabel,emojiLabel,attachLabel)) {
                    val control=bounds { it.contentDescription?.toString()==label }
                    assertTrue("The whole panel lit up for $label",pressDelta(control)<4)
                }
                assertTrue("The editor did not highlight the panel",pressDelta(editor)>=5)
            }
        } finally {
            root.deleteRecursively()
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }

    @Test fun shareReviewButtonsFillTheRowAndStackWhenSpaceIsTight() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val cancel=context.getString(android.R.string.cancel)
        val send=context.getString(R.string.share_send)
        val width=mutableStateOf(280.dp)
        fun button(node:AccessibilityNodeInfo?,label:String):Rect? {
            if(node==null) return null
            if(node.text?.toString()==label) {
                val clickable=generateSequence(node) { it.parent }.firstOrNull { it.isClickable } ?: return null
                return Rect().also(clickable::getBoundsInScreen)
            }
            for(index in 0 until node.childCount) button(node.getChild(index),label)?.let { return it }
            return null
        }
        fun awaitButtons(stacked:Boolean):Pair<Rect,Rect> {
            repeat(60) {
                val root=ins.uiAutomation.rootInActiveWindow
                val left=button(root,cancel)
                val right=button(root,send)
                if(left!=null && right!=null && (left.top!=right.top)==stacked) return left to right
                SystemClock.sleep(100)
            }
            throw AssertionError("Share buttons did not ${if(stacked) "stack" else "fit in one row"}")
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme {
                    Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Box(Modifier.width(width.value)) { ShareReviewActions(true,{},{}) }
                    }
                }
            } }
            val (left,right)=awaitButtons(stacked=false)
            assertTrue(left.right<right.left || right.right<left.left)
            assertTrue(kotlin.math.abs(left.width()-right.width())<=1)
            scenario.onActivity { width.value=185.dp }
            val (top,bottom)=awaitButtons(stacked=true)
            assertTrue(top.bottom<=bottom.top)
            assertEquals(top.left,bottom.left)
            assertEquals(top.right,bottom.right)
        }
    }

    @Test fun unreadChatJumpRepeatedlySwitchesCategoriesAndSkipsVisibleCards():Unit = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val context=ins.targetContext
        val root=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"unread-cards-").toFile()
        val keyPrefix="unread-cards-${newId()}"
        val aliases=mutableListOf<String>()
        var fixtureTransport:DirectTransport?=null
        suspend fun profile(name:String):Repository {
            val alias="$keyPrefix-$name".also(aliases::add)
            val sandbox=object:ContextWrapper(context) {
                override fun getFilesDir()=File(root,name).apply { mkdirs() }
            }
            return Repository(sandbox,Identity(alias)).also { it.load(); it.finishProfileWithAvatar(name,"","") }
        }
        fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
            if(node==null) return null
            if(node.text?.toString()==label || node.contentDescription?.toString()==label) return node
            for(index in 0 until node.childCount) find(node.getChild(index),label)?.let { return it }
            return null
        }
        fun labels(node:AccessibilityNodeInfo?):List<String> = if(node==null) emptyList() else
            listOfNotNull(node.text?.toString(),node.contentDescription?.toString())+
                (0 until node.childCount).flatMap { labels(node.getChild(it)) }
        fun await(label:String,shown:Boolean=true):AccessibilityNodeInfo? {
            repeat(60) {
                val node=find(ins.uiAutomation.rootInActiveWindow,label)
                if((node!=null)==shown) return node
                Thread.sleep(100)
            }
            throw AssertionError("Unexpected visibility of $label. Screen: ${labels(ins.uiAutomation.rootInActiveWindow)}")
        }
        fun click(node:AccessibilityNodeInfo) {
            var clickable:AccessibilityNodeInfo?=node
            while(clickable!=null && !clickable.isClickable) clickable=clickable.parent
            val bounds=Rect()
            checkNotNull(clickable).getBoundsInScreen(bounds)
            val downTime=SystemClock.uptimeMillis()
            for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                val event=MotionEvent.obtain(downTime,SystemClock.uptimeMillis(),action,
                    bounds.exactCenterX(),bounds.exactCenterY(),0)
                try {
                    event.source=InputDevice.SOURCE_TOUCHSCREEN
                    assertTrue(ins.uiAutomation.injectInputEvent(event,true))
                } finally { event.recycle() }
            }
        }
        try {
            val local=profile("Local fixture")
            val first=profile("Visible fixture")
            val second=profile("Second fixture")
            val third=profile("Third fixture")
            val transport=DirectTransport(local,0).also { fixtureTransport=it }
            for(remote in listOf(first,second,third)) {
                local.addPeer(local.parseInvitation(remote.invitation()),"127.0.0.1")
                local.receive(remote.identity.id,Packet(name=remote.state.value.name,status="",
                    event=Event(chatId=local.identity.id,origin=remote.identity.id,kind=Kind.MESSAGE,text="Unread fixture")))
            }
            local.showContactFolders(true)
            local.compactChatList(true)
            local.saveContactFolder(ContactFolder(newId(),"Second category","📁",setOf(second.identity.id)))
            local.saveContactFolder(ContactFolder(newId(),"Third category","📁",setOf(third.identity.id)))
            val jump=context.getString(R.string.next_unread_chat)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    Submarine(local,transport,null,null,invitationHandled={},handledChat={})
                } }
                await("Visible fixture")
                fun portholeBounds():Rect {
                    repeat(60) {
                        val root=ins.uiAutomation.rootInActiveWindow
                        val description=labels(root).firstOrNull { it.startsWith("Субмарина ") }
                        val port=description?.let { find(root,it) }
                        if(port!=null && root!=null) {
                            val bounds=Rect().also(port::getBoundsInScreen)
                            val window=Rect().also(root::getBoundsInScreen)
                            if(bounds.centerY()<window.centerY() && bounds.right<window.right &&
                                bounds.width()<window.width()/3) return bounds
                        }
                        SystemClock.sleep(100)
                    }
                    throw AssertionError("The compact porthole has not reached the chat list header")
                }
                val initialPorthole=portholeBounds()
                fun visit(expected:List<String>) {
                    expected.forEachIndexed { index,name ->
                        await(jump)
                        SystemClock.sleep(250)
                        click(checkNotNull(await(jump)))
                        try { await(name) } catch(error:AssertionError) {
                            throw AssertionError("Tap ${index+1} of ${expected.size}: ${error.message}",error)
                        }
                        assertEquals(initialPorthole,portholeBounds())
                    }
                }
                visit(listOf("Second fixture","Third fixture","Visible fixture","Second fixture"))
                local.read(third.identity.id)
                visit(listOf("Visible fixture","Second fixture"))
                local.read(first.identity.id)
                await(jump,false)
                fun swipe(from:String,to:String,left:Boolean,commit:Boolean=true) {
                    val card=Rect().also(checkNotNull(await(from))::getBoundsInScreen)
                    val screen=Rect().also(ins.uiAutomation.rootInActiveWindow::getBoundsInScreen)
                    val start=screen.width()*if(left) .78f else .22f
                    val direction=if(left) -1 else 1
                    val down=SystemClock.uptimeMillis()
                    var trackedFinger=false
                    for(step in 0..14) {
                        val action=when(step) { 0 -> MotionEvent.ACTION_DOWN; 14 -> MotionEvent.ACTION_UP; else -> MotionEvent.ACTION_MOVE }
                        val distance=if(commit) .56f else .17f
                        val x=screen.left+start+direction*screen.width()*distance*step/14
                        val event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,card.exactCenterY(),0)
                        try {
                            event.source=InputDevice.SOURCE_TOUCHSCREEN
                            assertTrue(ins.uiAutomation.injectInputEvent(event,true))
                        } finally { event.recycle() }
                        SystemClock.sleep(14)
                        if(step in 4..6 && commit && !trackedFinger) {
                            if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                            find(ins.uiAutomation.rootInActiveWindow,from)?.let { node ->
                                val moved=Rect().also(node::getBoundsInScreen)
                                trackedFinger=(moved.centerX()-card.centerX())*direction>0
                            }
                        }
                    }
                    if(commit) {
                        await(to)
                        assertTrue("The current list must move while the finger is down",trackedFinger)
                    } else {
                        SystemClock.sleep(350)
                        await(from)
                        await(to,false)
                    }
                    assertEquals(initialPorthole,portholeBounds())
                }
                swipe("Second fixture","Third fixture",left=true,commit=false)
                swipe("Second fixture","Third fixture",left=true)
                swipe("Third fixture","Second fixture",left=false)
            }
        } finally {
            fixtureTransport?.stop()
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); aliases.forEach(::deleteEntry) }
            check(root.canonicalFile.parentFile==context.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }

    @Test fun attachmentShowsWaitingAndHidesCancelAfterTheLastByte() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext
        val progress=mutableStateOf<AttachmentSending?>(AttachmentSending(.5f) {})
        val file=mutableStateOf(Attachment(newId(),"preview.png","image/png",1,""))
        val cancel=app.getString(R.string.cancel_attachment_send)
        val awaiting=app.getString(R.string.awaiting_attachment_confirmation)
        fun contains(node:AccessibilityNodeInfo?,label:String):Boolean = node!=null &&
            (node.contentDescription?.contains(label)==true || (0 until node.childCount).any { contains(node.getChild(it),label) })
        fun waitFor(label:String,shown:Boolean) {
            repeat(80) {
                if(contains(ins.uiAutomation.rootInActiveWindow,label)==shown) return
                Thread.sleep(100)
            }
            throw AssertionError("Unexpected attachment control visibility: $label")
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                MaterialTheme { AttachmentWithSending(file.value,progress.value) { Text("Attachment preview") } }
            } }
            waitFor(cancel,true)
            scenario.onActivity { progress.value=AttachmentSending(ATTACHMENT_BYTES_SENT,null) }
            waitFor(awaiting,true)
            waitFor(cancel,false)
            scenario.onActivity { progress.value=null }
            waitFor(awaiting,false)
            for(mime in listOf("audio/x-submarine-voice",VIDEO_CIRCLE_MIME)) {
                scenario.onActivity {
                    file.value=file.value.copy(mime=mime)
                    progress.value=AttachmentSending(.5f) {}
                }
                Thread.sleep(250)
                waitFor(cancel,false)
                waitFor(awaiting,false)
            }
        }
    }

    @Test fun openingChatReachesAnOlderUnreadMessage() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val id=newId()
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"unread-opening-").toFile()
        fun sandbox(name:String)=object:ContextWrapper(app) {
            override fun getFilesDir()=File(root,name).apply { mkdirs() }
        }
        val localKey="unread-opening-local-$id"
        val remoteKey="unread-opening-remote-$id"
        val repo=Repository(sandbox("local"),Identity(localKey))
        val remote=Repository(sandbox("remote"),Identity(remoteKey))
        try {
            repo.load()
            remote.load()
            val chat=remote.identity.id
            repo.addPeer(repo.parseInvitation(remote.invitation()),"127.0.0.1")
            val message=Event(chatId=repo.identity.id,origin=chat,kind=Kind.MESSAGE,text="Older unread $id")
            repo.receive(chat,Packet(name="Peer",status="",event=message))
            repeat(36) { repo.send(chat,"Later outgoing message $it") }
            assertFalse(message.id in repo.state.value.seen)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        val state=repo.state.collectAsState().value
                        ChatScreen(repo=repo,chat=chat,peer=state.peers.first(),messages=messages(state,chat,repo.identity.id),
                            link=null,draft="",onDraft={},quote="",editing=false,files=emptyList(),busy=false,back={},
                            cancel={},attach={},send={},call={},exportHistory={},clearHistory={},replySelection={},
                            forwardSelection={},selected=emptySet(),toggle={},clearSelection={},deleteSelection={},
                            editSelection={},menu={},open={},save={},info={})
                    }
                } }
                kotlinx.coroutines.withTimeout(10_000) {
                    while(message.id !in repo.state.value.seen) kotlinx.coroutines.delay(100)
                }
            }
        } finally {
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
            java.security.KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                deleteEntry(localKey)
                deleteEntry(remoteKey)
            }
        }
    }

    @Test fun anOffscreenReactionOpensItsMessageAndClearsTheCounter() = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext
        val id=newId()
        val root=File(app.cacheDir,"reaction-test-$id").apply { mkdirs() }
        fun sandbox(name:String)=object:ContextWrapper(app) {
            override fun getFilesDir()=File(root,name).apply { mkdirs() }
        }
        fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
            if(node==null) return null
            if(node.text?.contains(label)==true || node.contentDescription?.contains(label)==true) return node
            for(index in 0 until node.childCount) find(node.getChild(index),label)?.let { return it }
            return null
        }
        fun waitFor(label:String):AccessibilityNodeInfo {
            repeat(80) {
                find(ins.uiAutomation.rootInActiveWindow,label)?.let { return it }
                Thread.sleep(100)
            }
            throw AssertionError("Missing UI label: $label")
        }
        val me=Repository(sandbox("me"),Identity("reaction-test-me-$id"))
        val other=Repository(sandbox("peer"),Identity("reaction-test-peer-$id"))
        try {
            me.load()
            other.load()
            val chat=other.identity.id
            me.addPeer(me.parseInvitation(other.invitation()),"127.0.0.1")
            repeat(36) { me.send(chat,"Reaction fixture $it") }
            val target=me.state.value.events.first { it.kind==Kind.MESSAGE }.messageId
            val uncovered=mutableStateOf(true)
            val selected=mutableStateOf(emptySet<String>())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        val state=me.state.collectAsState().value
                        ChatScreen(repo=me,chat=chat,peer=state.peers.first(),messages=messages(state,chat,me.identity.id),
                            link=null,draft="",onDraft={},quote="",editing=false,files=emptyList(),busy=false,back={},
                            cancel={},attach={},send={},call={},exportHistory={},clearHistory={},replySelection={},
                            forwardSelection={},selected=selected.value,toggle={},clearSelection={},deleteSelection={},
                            editSelection={},menu={},open={},save={},info={},readingVisible=uncovered.value)
                    }
                } }
                waitFor("Reaction fixture 35")
                val reaction=Event(chatId=me.identity.id,origin=chat,kind=Kind.REACTION,targetAuthor=me.identity.id,
                    messageId=target,revision=1,text=reactionChoices.first())
                me.receive(chat,Packet(name="Peer",status="",event=reaction))
                val label=app.getString(R.string.unread_reactions_button,1)
                var button=waitFor(label)
                Thread.sleep(500)
                val latest=android.graphics.Rect().also(waitFor("Reaction fixture 35")::getBoundsInScreen)
                val badge=android.graphics.Rect().also(waitFor(label)::getBoundsInScreen)
                assertTrue("The unread counter must stay below the last message: $latest $badge",latest.bottom<=badge.top)
                for(covered in listOf(true,false)) {
                    scenario.onActivity { uncovered.value=!covered }
                    Thread.sleep(450)
                    assertEquals(latest,Rect().also(waitFor("Reaction fixture 35")::getBoundsInScreen))
                    assertEquals(badge,Rect().also(waitFor(label)::getBoundsInScreen))
                    assertEquals(1,me.state.value.unreadReactions[chat]?.size)
                }
                scenario.onActivity { selected.value=setOf(me.state.value.events.last { it.kind==Kind.MESSAGE }.id) }
                Thread.sleep(450)
                assertEquals(latest,Rect().also(waitFor("Reaction fixture 35")::getBoundsInScreen))
                scenario.onActivity { selected.value=emptySet() }
                Thread.sleep(450)
                button=waitFor(label)
                while(!button.isClickable && button.parent!=null) button=button.parent
                assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                waitFor("Reaction fixture 0")
                kotlinx.coroutines.withTimeout(5_000) {
                    while(me.state.value.unreadReactions[chat].orEmpty().isNotEmpty()) kotlinx.coroutines.delay(100)
                }
            }
        } finally {
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
            java.security.KeyStore.getInstance("AndroidKeyStore").apply {
                load(null)
                deleteEntry("reaction-test-me-$id")
                deleteEntry("reaction-test-peer-$id")
            }
        }
    }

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
        val chat=newId()
        val root = File(app.cacheDir,"chat-scroll-$chat").apply { mkdirs() }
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
        fun text(value: String) = find(instrumentation.uiAutomation.rootInActiveWindow) {
            it.text?.contains(value)==true || it.contentDescription?.contains(value)==true
        }
        fun waitFor(value: String) {
            repeat(30) { if(text(value) != null) return; Thread.sleep(100) }
            fail("Missing UI text: $value")
        }
        try {
            val repo = Repository(context); repo.load()
            fun message(label: String,author: String = "peer") = Message(Event(chatId = chat,origin = author,text = label),label,false,false,true,false)
            val history = mutableStateOf((0..59).map { message("Fixture message $it") })
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        ChatScreen(repo = repo,chat = chat,peer = null,messages = history.value,link = null,draft = "",onDraft = {},quote = "",editing = false,files = emptyList(),busy = false,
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
