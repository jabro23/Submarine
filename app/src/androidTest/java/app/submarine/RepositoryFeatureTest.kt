package app.submarine

import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RepositoryFeatureTest {
    @Test fun albumPersistsAsOneGroupAndReadWorksWithoutReceipts() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(app.cacheDir,"feature-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getFilesDir() = directory }
        val image = File(File(app.cacheDir,"exports").apply { mkdirs() },"fixture-${UUID.randomUUID()}.png")
        try {
            val bitmap = Bitmap.createBitmap(16,16,Bitmap.Config.ARGB_8888)
            image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }; bitmap.recycle()
            val repo = Repository(context); repo.load(); assertTrue(repo.ready.value)
            val uri = FileProvider.getUriForFile(app,"app.submarine.files",image)
            val files = listOf(repo.importFile(uri),repo.importFile(uri))
            repo.sendAlbum(repo.identity.id,"Два фото","",files)
            repo.setAvatar(uri)
            assertTrue(repo.state.value.avatar.isNotEmpty())
            val restored = Repository(context); restored.load()
            assertEquals(repo.state.value.avatar,restored.state.value.avatar)
            val groups = messageGroups(messages(restored.state.value,repo.identity.id,repo.identity.id))
            assertEquals(1,groups.size); assertEquals(2,groups.single().size)
            assertEquals("Два фото",groups.single().first().text)
            assertArrayEquals(image.readBytes(),restored.attachmentBytes(repo.identity.id,files.first()))
            val peer = "b".repeat(64)
            restored.addPeer(Invitation(fingerprint = peer,name = "Test",hosts = listOf("127.0.0.1")),"127.0.0.1")
            restored.settings(true,false,true)
            restored.receive(peer,Packet(name = "Test",status = "",event = Event(chatId = "ignored",origin = "ignored",text = "hello")))
            assertEquals(1,unreadMessages(restored.state.value,peer,repo.identity.id).size)
            restored.read(peer)
            assertTrue(unreadMessages(restored.state.value,peer,repo.identity.id).isEmpty())
            assertFalse(restored.state.value.events.any { it.kind == Kind.READ })
            restored.reportRead(peer)
            assertEquals(1,restored.state.value.events.count { it.kind == Kind.READ })
            assertFalse(restored.state.value.sendReadReceipts)
            restored.reportRead(peer)
            assertEquals(1,restored.state.value.events.count { it.kind == Kind.READ })
            val again = Repository(context); again.load()
            assertTrue(unreadMessages(again.state.value,peer,repo.identity.id).isEmpty())
            val received = messages(again.state.value,peer,repo.identity.id).single()
            val outboxBefore = again.state.value.outbox
            again.deleteMessages(listOf(received),false)
            assertEquals(outboxBefore,again.state.value.outbox)
            val hiddenReload = Repository(context); hiddenReload.load()
            assertTrue(messages(hiddenReload.state.value,peer,repo.identity.id).isEmpty())
            hiddenReload.send(peer,"edit me")
            val own = messages(hiddenReload.state.value,peer,repo.identity.id).single()
            hiddenReload.edit(own,"edited")
            assertEquals("edited",messages(hiddenReload.state.value,peer,repo.identity.id).single().text)
            hiddenReload.deleteMessages(listOf(own),true)
            assertTrue(messages(hiddenReload.state.value,peer,repo.identity.id).single().deleted)
            val deletion = hiddenReload.state.value.events.last()
            assertEquals(Kind.DELETE,deletion.kind)
            assertTrue(deletion.id in hiddenReload.state.value.outbox)
            hiddenReload.clearHistory(peer)
            hiddenReload.send(peer,"new after clear")
            assertEquals("new after clear",messages(hiddenReload.state.value,peer,repo.identity.id).single().text)
            val sourceMessage = groups.single().first()
            hiddenReload.forward(sourceMessage,repo.identity.id)
            val saved = messages(hiddenReload.state.value,repo.identity.id,repo.identity.id).last()
            assertTrue(saved.base.forwarded)
            assertNotEquals(sourceMessage.base.attachment!!.id,saved.base.attachment!!.id)
            assertArrayEquals(image.readBytes(),hiddenReload.attachmentBytes(repo.identity.id,saved.base.attachment!!))
            val reference = ReplyReference(saved.base.messageId,saved.base.origin,saved.text.take(500),saved.base.attachment!!.name)
            hiddenReload.send(repo.identity.id,"Ответ на фото",replyTo = reference)
            assertEquals(reference,messages(hiddenReload.state.value,repo.identity.id,repo.identity.id).last().base.replyTo)
        } finally {
            image.delete()
            check(directory.canonicalFile.parentFile == app.cacheDir.canonicalFile)
            directory.deleteRecursively()
        }
    }
}
