package app.submarine

import android.content.ContextWrapper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.EncryptedFiles
import app.submarine.data.Repository
import app.submarine.net.Identity
import app.submarine.net.digest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AttachmentStorageDeviceTest {
    @Test fun storageSettingsExposeSeparateManualAndArchiveActions() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val landscape=InstrumentationRegistry.getArguments().getString("landscapePreview")=="true"
        var scrollEnd:(()->Unit)?=null
        fun contains(node:AccessibilityNodeInfo?,label:String):Boolean {
            if(node==null) return false
            if(node.isVisibleToUser && node.text?.toString()?.contains(label)==true) return true
            return (0 until node.childCount).any { contains(node.getChild(it),label) }
        }
        fun expect(label:Int) {
            val text=ins.targetContext.getString(label)
            val deadline=SystemClock.elapsedRealtime()+8_000
            while(SystemClock.elapsedRealtime()<deadline) {
                if(contains(ins.uiAutomation.rootInActiveWindow,text)) return
                SystemClock.sleep(100)
            }
            fail("Missing settings row: $text")
        }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                if(landscape) activity.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                else activity.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                activity.setContent {
                    MaterialTheme {
                        val scroll=rememberScrollState()
                        val scope=rememberCoroutineScope()
                        SideEffect { scrollEnd={ scope.launch { scroll.scrollTo(scroll.maxValue) };Unit } }
                        Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                            app.submarine.ui.AttachmentCacheSettings((activity.application as SubmarineApp).repository)
                        }
                    }
                }
            }
            expect(R.string.storage_space_used)
            screen.onActivity { scrollEnd?.invoke() }
            expect(R.string.storage_clean_now)
            if(!landscape) expect(R.string.storage_archive_now)
        }
    }

    @Test fun unusedAgePersistsAndLiveOriginalIsPreserved()=runBlocking {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val directory=kotlin.io.path.createTempDirectory(target.cacheDir.toPath(),"storage-policy-").toFile()
        val roots=(1..2).map { File(directory,"profile-$it").apply { mkdirs() } }
        val aliases=(1..2).map { "storage-test-${newId()}" }
        val contexts=roots.map { root -> object:ContextWrapper(target) { override fun getFilesDir()=root } }
        val repositories=contexts.mapIndexed { i,context -> Repository(context,Identity(aliases[i])) }
        try {
            repositories.forEach { it.load() }
            val receiver=repositories[0]
            val sender=repositories[1]
            receiver.profile("Receiver","")
            sender.profile("Sender","")
            receiver.addPeer(receiver.parseInvitation(sender.invitation()),"")
            assertEquals(90,receiver.state.value.attachmentStoragePolicy.unusedDays)
            assertTrue(receiver.state.value.attachmentStoragePolicy.emergencyEnabled)
            assertFalse(receiver.state.value.autoOffloadAttachments)
            val bytes="sample attachment".encodeToByteArray()
            val attachment=Attachment(newId(),"test.txt","text/plain",bytes.size,digest(bytes))
            val event=Event(chatId=receiver.identity.id,origin=sender.identity.id,attachment=attachment)
            val packet=Packet(name="Sender",status="",event=event,data=android.util.Base64.encodeToString(bytes,android.util.Base64.NO_WRAP))
            assertEquals(event.id,receiver.receive(sender.identity.id,packet).acknowledgment)
            receiver.cleanUnusedAttachments(manual=true)
            assertArrayEquals(bytes,receiver.attachmentBytes(sender.identity.id,attachment))
            receiver.clearHistory(sender.identity.id)
            receiver.cleanUnusedAttachments(manual=true)
            val files=EncryptedFiles(contexts[0])
            val marker="attachment-orphan-${receiver.identity.id}-${attachment.sha256}"
            assertTrue(files.exists(marker))
            assertTrue(files.exists("file-${sender.identity.id}-${attachment.id}"))
            files.write(marker,(System.currentTimeMillis()-91*STORAGE_DAY_MS).toString().encodeToByteArray())
            receiver.cleanUnusedAttachments(manual=false)
            assertFalse(files.exists("file-${sender.identity.id}-${attachment.id}"))
            assertTrue(receiver.state.value.events.any { it.id==event.id })
        } finally {
            val store=java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            aliases.forEach { store.deleteEntry(it) }
            check(directory.canonicalFile.parentFile==target.cacheDir.canonicalFile)
            directory.deleteRecursively()
        }
        Unit
    }
}
