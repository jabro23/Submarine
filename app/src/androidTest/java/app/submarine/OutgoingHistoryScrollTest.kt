package app.submarine

import android.content.ContextWrapper
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.EncryptedFiles
import app.submarine.data.HistoryStore
import app.submarine.data.Repository
import app.submarine.net.Identity
import app.submarine.ui.GroupPage
import app.submarine.ui.PreparedChatHistory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore

class OutgoingHistoryScrollTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private val automation=instrumentation.uiAutomation

    private fun find(node:AccessibilityNodeInfo?,predicate:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
        if(node==null) return null
        if(predicate(node)) return node
        for(i in 0 until node.childCount) find(node.getChild(i),predicate)?.let { return it }
        return null
    }

    private fun history():AccessibilityNodeInfo? {
        if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
        return find(automation.rootInActiveWindow) { it.isScrollable && it.isVisibleToUser }
    }

    private fun visible(label:String)=find(history()) {
        it.isVisibleToUser && (it.text?.toString()==label || it.contentDescription?.toString()==label)
    }!=null

    private fun await(label:String) {
        val deadline=SystemClock.elapsedRealtime()+12_000
        while(SystemClock.elapsedRealtime()<deadline) {
            val scroll=history()
            val atTail=scroll?.actionList?.none { it.id==AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }==true
            if(atTail && visible(label)) return
            SystemClock.sleep(80)
        }
        throw AssertionError("Latest message did not scroll into view: $label")
    }

    private fun moveAwayFrom(label:String) {
        repeat(5) {
            if(!visible(label)) return
            assertTrue("History scroll backward must work",
                history()?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)==true)
            SystemClock.sleep(400)
        }
        assertFalse("The previous latest message must be outside the viewport",visible(label))
    }

    @Test fun ownMessagesScrollToTheEndInPersonalAndGroupHistory()=runBlocking<Unit> {
        val app=instrumentation.targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"outgoing-tail").toFile()
        val alias="outgoing-tail-"+newId()
        val context=object:ContextWrapper(app) {
            override fun getFilesDir()=root
            override fun getCacheDir()=root
            override fun getDatabasePath(name:String)=File(root,name)
        }
        try {
            val seed=Repository(context,Identity(alias)).also { it.load(); it.finishProfile("Scroll test","",null) }
            val self=seed.identity.id
            val peer=Peer("a".repeat(64),"Personal scroll test","")
            val groupId=newId()
            val oldMessages=List(35) { Event(chatId=peer.id,origin=peer.id,timestamp=1_000L+it,text="Personal history $it") }
            val oldLines=List(35) { GroupLine(newId(),self,"Scroll test","Group history $it",1_000L+it) }
            val group=SubGroup(groupId,self,"Group scroll test",setOf(self),lines=oldLines)
            val historyStore=HistoryStore(context,EncryptedFiles(context))
            historyStore.save(checkNotNull(historyStore.load()).copy(peers=listOf(peer),events=oldMessages,
                seen=oldMessages.mapTo(hashSetOf()) { it.id },groups=listOf(group)))

            val repo=Repository(context,Identity(alias)).also { it.load() }
            val video=File(root,"circle.mp4")
            instrumentation.context.assets.open("circle-preview-24fps.mp4").use { input ->
                video.outputStream().use { input.copyTo(it) }
            }
            val circle=repo.importVideoCircle(video)
            val sound=File(root,"voice.wav")
            val pcmSize=16_000
            sound.writeBytes(ByteBuffer.allocate(44+pcmSize).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray()); putInt(36+pcmSize); put("WAVEfmt ".toByteArray()); putInt(16)
                putShort(1); putShort(1); putInt(8_000); putInt(16_000); putShort(2); putShort(16)
                put("data".toByteArray()); putInt(pcmSize)
            }.array())
            val voice=repo.importVoice(sound)
            val document=File(root,"Scroll attachment.txt").apply { writeText("Fixture attachment") }
            val attachment=repo.importFile(Uri.fromFile(document))
            val voiceLabel=app.getString(R.string.ui_listen_to_the_voice)

            for(isGroup in listOf(false,true)) {
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity { activity -> activity.setContent {
                        MaterialTheme {
                            val state=repo.state.collectAsState().value
                            if(isGroup) GroupPage(repo,state,groupId,open={},save={},forward={},close={})
                            else {
                                val items=remember(state.events,state.delivered,state.localTimelineTimes) {
                                    messages(state,peer.id,self)
                                }
                                val prepared=remember(items) { PreparedChatHistory(items,chatTimeline(items,state.callHistory,peer.id)) }
                                ChatScreen(repo,peer.id,peer,items,null,"",{},"",false,emptyList(),false,
                                    back={},cancel={},attach={},send={},call={},exportHistory={},clearHistory={},
                                    replySelection={},forwardSelection={},selected=emptySet(),toggle={},clearSelection={},
                                    deleteSelection={},editSelection={},menu={},open={},save={},info={},preparedHistory=prepared,
                                    readingVisible=false)
                            }
                        }
                    } }
                    var previous=if(isGroup) "Group history 34" else "Personal history 34"
                    await(previous)
                    val types=listOf(
                        Triple("Sent text",null,false),
                        Triple("",attachment,false),
                        Triple("",voice,false),
                        Triple("Radiogram payload",null,true),
                        Triple("",circle,false)
                    )
                    val labels=listOf("Sent text",attachment.name,voiceLabel,"Радиограмма","Видеокружок")
                    for((index,item) in types.withIndex()) {
                        val (body,file,radio)=item
                        moveAwayFrom(previous)
                        if(isGroup) repo.sendGroup(groupId,body,listOfNotNull(file),radiogram=radio)
                        else if(file==attachment) repo.sendAlbum(peer.id,body,"",listOf(attachment))
                        else repo.send(peer.id,body,attachment=file,radiogram=radio)
                        await(labels[index])
                        // The row may initially be animated from zero height; wait for its footer.
                        SystemClock.sleep(400)
                        assertTrue("The outgoing row must remain visible after expansion",visible(labels[index]))
                        previous=labels[index]
                    }
                    val finalLabel=if(isGroup) "Newest group text" else "Newest personal text"
                    if(isGroup) repo.sendGroup(groupId,finalLabel,emptyList()) else repo.send(peer.id,finalLabel)
                    await(finalLabel)
                }
            }
        } finally {
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }
}
