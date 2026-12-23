package app.submarine

import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.EncryptedFiles
import app.submarine.data.HistoryStore
import app.submarine.data.IncomingEventResult
import app.submarine.data.Repository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class RepositoryFeatureTest {
    @Test fun signedInvitationWithoutHostCanBeSavedAndPreservesAnExistingRoute() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(target.cacheDir, "hostless-invitation-${newId()}").apply { mkdirs() }
        fun fixture(name: String) = object : ContextWrapper(target) {
            private val directory = File(root, name).apply { mkdirs() }
            override fun getFilesDir() = directory
        }
        try {
            val recipient = Repository(fixture("recipient")).also { it.load() }
            val sender = app.submarine.net.Identity("hostless-invitation-${newId()}")
            val signed = app.submarine.net.signedDirectInvitation(sender, "Fixture", emptyList())
            val parsed = recipient.parseInvitation(encodeInvitationLink(signed), requireSupportedTransport = true)
            recipient.addPeer(parsed, "")
            assertEquals("", recipient.state.value.peers.single().host)
            recipient.addPeer(parsed, "127.0.0.1")
            recipient.addPeer(parsed, "")
            assertEquals("127.0.0.1", recipient.state.value.peers.single().host)
            assertTrue(runCatching { recipient.addPeer(parsed.copy(signature = ""), "") }.isFailure)
        } finally {
            check(root.canonicalFile.parentFile == target.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
        Unit
    }
    @Test fun controlQuotaDefersWithoutAcknowledgingAndRestartRecognizesExactDuplicate() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val directory=File(app.cacheDir,"control-quota-${UUID.randomUUID()}").apply { mkdirs() }
        val context=object:ContextWrapper(app) { override fun getFilesDir()=directory }
        try {
            var now=100L
            val repo=Repository(context,incomingClock={ now }).also { it.load() }
            val peer="a".repeat(64)
            repo.addPeer(Invitation(fingerprint=peer,name="Fixture",hosts=listOf("127.0.0.1")),"127.0.0.1")
            val packets=List(41) {
                val text=codec.encodeToString(GroupWire.serializer(),GroupWire("invite",newId(),value="Fixture"))
                Packet(name="Fixture",status="",event=Event(chatId=peer,origin=peer,kind=Kind.GROUP,text=text))
            }
            for(packet in packets.take(40)) {
                val id=checkNotNull(packet.event).id
                assertEquals(IncomingEventResult.Applied(id),repo.receive(peer,packet))
            }
            val last=packets.last()
            val event=checkNotNull(last.event)
            assertEquals(IncomingEventResult.RetryLater,repo.receive(peer,last))
            assertTrue(repo.state.value.events.none { it.id==event.id })
            now+=60_000
            assertEquals(IncomingEventResult.Applied(event.id),repo.receive(peer,last))
            val restarted=Repository(context).also { it.load() }
            assertEquals(IncomingEventResult.Duplicate(event.id),restarted.receive(peer,last))
            val changed=event.copy(text=codec.encodeToString(GroupWire.serializer(),
                GroupWire("invite",newId(),value="Different")))
            assertEquals(IncomingEventResult.IdentityConflict,restarted.receive(peer,last.copy(event=changed)))
            assertEquals(1,restarted.state.value.events.count { it.id==event.id })
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun futureMeshLineWithoutRosterDoesNotBecomeADuplicate() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val directory=File(app.cacheDir,"early-mesh-${UUID.randomUUID()}").apply { mkdirs() }
        val context=object:ContextWrapper(app) { override fun getFilesDir()=directory }
        try {
            val seed=Repository(context).also { it.load() }
            val peer="a".repeat(64)
            val admin="b".repeat(64)
            seed.addPeer(Invitation(fingerprint=peer,name="Peer",hosts=listOf("127.0.0.1")),"127.0.0.1")
            val group=SubGroup(newId(),admin,"Fixture",setOf(admin,seed.identity.id),version=1)
            val store=HistoryStore(context,EncryptedFiles(context))
            store.save(checkNotNull(store.load()).copy(groups=listOf(group)))
            val row=GroupLine(newId(),peer,"Peer","Early",500)
            val wire=GroupWire("meshLine",group.id,line=row,version=2)
            val event=Event(chatId=peer,origin=peer,kind=Kind.GROUP,text=codec.encodeToString(GroupWire.serializer(),wire))
            repeat(2) {
                val repo=Repository(context).also { it.load() }
                assertEquals(IncomingEventResult.RetryLater,repo.receive(peer,Packet(name="Peer",status="",event=event)))
                assertFalse(repo.state.value.events.any { it.id==event.id })
            }
        } finally { directory.deleteRecursively() }
        Unit
    }

    @Test fun lateGroupLineSurvivesLargeHistoryAndRestart() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val directory=File(app.cacheDir,"late-group-${UUID.randomUUID()}").apply { mkdirs() }
        val context=object:ContextWrapper(app) { override fun getFilesDir()=directory }
        try {
            val seed=Repository(context).also { it.load() }
            val admin="a".repeat(64)
            seed.addPeer(Invitation(fingerprint=admin,name="Admin",hosts=listOf("127.0.0.1")),"127.0.0.1")
            val groupId=newId()
            val rows=List(2000) { GroupLine(newId(),admin,"Admin","Newer",1000L+it) }
            val group=SubGroup(groupId,admin,"Fixture",setOf(admin,seed.identity.id),lines=rows)
            val store=HistoryStore(context,EncryptedFiles(context))
            store.save(checkNotNull(store.load()).copy(groups=listOf(group)))
            val repo=Repository(context).also { it.load() }
            val late=GroupLine(newId(),admin,"Admin","Late",500)
            val wire=codec.encodeToString(GroupWire.serializer(),GroupWire("line",groupId,line=late))
            val event=Event(chatId=admin,origin=admin,kind=Kind.GROUP,text=wire)
            val packet=Packet(name="Admin",status="",event=event)
            assertEquals(IncomingEventResult.Applied(event.id),repo.receive(admin,packet))
            val reloaded=Repository(context).also { it.load() }
            assertEquals(late,reloaded.state.value.groups.single().lines.first())
            assertEquals(2001,reloaded.state.value.groups.single().lines.size)
            assertTrue(late.id in reloaded.state.value.groupUnread[groupId].orEmpty())
            assertEquals(IncomingEventResult.Duplicate(event.id),reloaded.receive(admin,packet))
            reloaded.seeGroupMessages(groupId,setOf(late.id))
            // A repair may temporarily remove an indexed line. Its next authenticated
            // copy has a different envelope ID but the same logical message identity.
            val seenState=reloaded.state.value
            val repairStore=HistoryStore(context,EncryptedFiles(context))
            checkNotNull(repairStore.load())
            repairStore.save(seenState.copy(groups=seenState.groups.map { it.copy(lines=it.lines.filterNot { it.id==late.id }) }))
            val restored=Repository(context).also { it.load() }
            val replay=event.copy(id=newId())
            assertEquals(IncomingEventResult.Applied(replay.id),restored.receive(admin,packet.copy(event=replay)))
            assertTrue(restored.state.value.groups.single().lines.any { it.id==late.id })
            assertFalse(late.id in restored.state.value.groupUnread[groupId].orEmpty())
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun visibleReadIsPersistedAndLeavesOffscreenUnreadMessages() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val directory=File(app.cacheDir,"visible-read-${UUID.randomUUID()}").apply { mkdirs() }
        val context=object:ContextWrapper(app) { override fun getFilesDir()=directory }
        try {
            val repo=Repository(context).also { it.load(); it.setReadReceipts(false) }
            val peer="a".repeat(64)
            repo.addPeer(Invitation(fingerprint=peer,name="Read fixture",hosts=listOf("127.0.0.1")),"127.0.0.1")
            val older=Event(chatId=peer,origin=peer,text="Offscreen")
            val visible=Event(chatId=peer,origin=peer,text="Visible")
            for(event in listOf(older,visible)) repo.receive(peer,Packet(name="Read fixture",status="",event=event))
            repo.read(peer,setOf(visible.id))
            val restarted=Repository(context).also { it.load() }
            assertEquals(listOf(older.id),unreadMessages(restarted.state.value,peer,restarted.identity.id).map { it.base.id })
            assertTrue(restarted.state.value.events.none { it.kind==Kind.READ })
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun sharingTheSameActivityReceiptDoesNotResendAnAlbum() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(app.cacheDir,"share-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context=object:ContextWrapper(app) { override fun getFilesDir()=root }
        val image=File(File(app.cacheDir,"exports").apply { mkdirs() },"share-${UUID.randomUUID()}.png")
        try {
            val bitmap=Bitmap.createBitmap(12,12,Bitmap.Config.ARGB_8888)
            image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
            bitmap.recycle()
            val repo=Repository(context).also { it.load(); it.finishProfile("Share fixture","",null) }
            val peer="a".repeat(64)
            repo.addPeer(Invitation(fingerprint=peer,name="Share destination",hosts=listOf("127.0.0.1")),"127.0.0.1")
            val uri=FileProvider.getUriForFile(app,app.packageName+".files",image)
            val receipt=newId()
            val progress=mutableListOf<Int>()
            repo.sendShared(peer,"A caption",listOf(uri,uri),receipt,progress::add)
            val restarted=Repository(context).also { it.load() }
            restarted.sendShared(peer,"A caption",listOf(uri,uri),receipt) { error("Repeated import") }
            val album=messages(restarted.state.value,peer,restarted.identity.id)
            assertEquals(listOf(1,2),progress)
            assertEquals(2,album.size)
            assertEquals(1,album.map { it.base.albumId }.distinct().size)
            assertEquals("A caption",album.first().text)
        } finally {
            image.delete()
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun importedMacroQueuesOneReplyAndSkipsHistory() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val directory=File(app.cacheDir,"macro-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context=object:ContextWrapper(app) { override fun getFilesDir()=directory }
        try {
            val repo=Repository(context).also { it.load() }
            val peer="a".repeat(64)
            repo.addPeer(Invitation(fingerprint=peer,name="Macro fixture",hosts=listOf("127.0.0.1")),"127.0.0.1")
            val json=File(directory,"ping.json").apply {
                writeText("""{"name":"Check","command":"/ping","reply":"Ready","cooldownSeconds":60}""")
            }
            repo.importChatMacro(android.net.Uri.fromFile(json))
            suspend fun command(event:Event,history:Long?=null) =
                repo.receive(peer,Packet(name="Macro fixture",status="",event=event),history)
            fun event()=Event(chatId=peer,origin=peer,text="/ping")
            command(event())
            assertTrue(repo.state.value.outbox.isEmpty())
            repo.enableChatMacro("/ping",true)
            command(event(),System.currentTimeMillis())
            assertTrue(repo.state.value.outbox.isEmpty())
            val live=event()
            command(live)
            command(live)
            command(event())
            val replies=repo.state.value.events.filter { it.origin==repo.identity.id }
            assertEquals(listOf("Ready"),replies.map { it.text })
            assertEquals(listOf(replies.single().id),repo.state.value.outbox)
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun movingAndDeletingFoldersPreservesTheContact() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(app.cacheDir,"folders-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getFilesDir() = directory }
        try {
            val repo = Repository(context)
            repo.load()
            val peer = "e".repeat(64)
            repo.addPeer(Invitation(fingerprint=peer,name="Folder fixture",hosts=listOf("127.0.0.1")),"127.0.0.1")
            val first=ContactFolder(newId(),"Работа","💼",setOf(peer))
            val second=ContactFolder(newId(),"Друзья","🐙",setOf(peer))
            repo.saveContactFolder(first)
            repo.saveContactFolder(second)
            val newPeer="f".repeat(64)
            repo.addPeer(Invitation(fingerprint=newPeer,name="New in folder",hosts=listOf("127.0.0.1")),"127.0.0.1",second.id)
            repo.orderContactFolder(second.id,listOf(newPeer,peer))
            val restored=Repository(context)
            restored.load()
            assertTrue(restored.state.value.contactFolders.first().members.isEmpty())
            assertEquals(second.copy(members=setOf(peer,newPeer),order=listOf(newPeer,peer)),restored.state.value.contactFolders.last())
            assertTrue(restored.state.value.chatOrder.isEmpty())
            restored.deleteContactFolder(second.id)
            assertTrue(restored.state.value.contactFolders.none { peer in it.members })
            assertEquals(setOf(peer,newPeer),restored.state.value.peers.map { it.id }.toSet())
        } finally { directory.deleteRecursively() }
        Unit
    }

    @Test fun aGroupCanMoveBetweenCategoriesAndSurvivesCategoryDeletion() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(app.cacheDir,"group-folders-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getFilesDir() = directory }
        try {
            val repo = Repository(context)
            repo.load()
            val peer = "e".repeat(64)
            repo.addPeer(Invitation(fingerprint=peer,name="Group fixture",hosts=listOf("127.0.0.1")),"127.0.0.1")
            repo.createGroup("Group fixture",setOf(peer))
            val group = repo.state.value.groups.single()
            val key = "group-"+group.id
            val first = ContactFolder(newId(),"Work","💼",setOf(key),listOf(key))
            val second = ContactFolder(newId(),"Friends","🐙",setOf(key),listOf(key))
            repo.saveContactFolder(first)
            repo.saveContactFolder(second)
            val restored = Repository(context)
            restored.load()
            assertEquals(first.copy(members=emptySet(),order=emptyList()),restored.state.value.contactFolders.first())
            assertEquals(second,restored.state.value.contactFolders.last())
            restored.deleteContactFolder(second.id)
            assertEquals(group.id,restored.state.value.groups.single().id)
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun delayedArrivalRemainsUnreadUntilItsRowIsSeen() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(app.cacheDir,"delayed-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getFilesDir() = directory }
        try {
            val repo = Repository(context)
            repo.load()
            val peer = "d".repeat(64)
            repo.addPeer(Invitation(fingerprint=peer,name="Delayed",hosts=listOf("127.0.0.1")),"127.0.0.1")
            val previous = Event(chatId=peer,origin=peer,text="Видимое сообщение")
            repo.receive(peer,Packet(name="Delayed",status="",event=previous))
            repo.send(peer,"Исходящее в очереди")
            val mine=messages(repo.state.value,peer,repo.identity.id).last().base
            val delayed=Event(chatId=peer,origin=peer,text="Запоздавшее",timestamp=previous.timestamp-300_000)
            repo.receive(peer,Packet(name="Delayed",status="",event=delayed))
            repo.read(peer,setOf(previous.id))
            assertEquals(listOf(delayed.id),unreadMessages(repo.state.value,peer,repo.identity.id).map { it.base.id })
            assertTrue(mine.id in repo.state.value.outbox)
            repo.acknowledge(mine)
            val restored=Repository(context)
            restored.load()
            assertEquals(listOf(previous.id,mine.id,delayed.id),messages(restored.state.value,peer,restored.identity.id).map { it.base.id })
        } finally {
            directory.deleteRecursively()
        }
        Unit
    }

    @Test fun albumPersistsAsOneGroupAndReadWorksWithoutReceipts() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(app.cacheDir,"feature-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getFilesDir() = directory }
        val image = File(File(app.cacheDir,"exports").apply { mkdirs() },"fixture-${UUID.randomUUID()}.png")
        try {
            val bitmap = Bitmap.createBitmap(16,16,Bitmap.Config.ARGB_8888)
            image.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }; bitmap.recycle()
            val repo = Repository(context); repo.load(); assertTrue(repo.ready.value)
            assertFalse(repo.state.value.mergeMinuteMessages)
            assertEquals("Пузырьки",repo.state.value.deliveryMode)
            assertEquals(BubbleStyle.GROUPED,repo.state.value.bubbleStyle)
            val originalName="Снимок — вечер 01.png"
            val uri = FileProvider.getUriForFile(app,app.packageName+".files",image,originalName)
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
            restored.sendAlbum(peer,"","",files)
            val outgoing=messages(restored.state.value,peer,restored.identity.id)
            assertEquals(2,outgoing.size)
            restored.cancelOutgoing(outgoing.last().base.id)
            assertEquals(listOf(outgoing.first().base.id),messages(restored.state.value,peer,restored.identity.id).map { it.base.id })
            assertTrue(outgoing.first().base.id in restored.state.value.outbox)
            assertFalse(outgoing.last().base.id in restored.state.value.outbox)
            restored.cancelOutgoing(outgoing.first().base.id)
            restored.setReadReceipts(false)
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
            assertTrue(messages(hiddenReload.state.value,peer,repo.identity.id).isEmpty())
            assertTrue(messages(Repository(context).also { it.load() }.state.value,peer,repo.identity.id).isEmpty())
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
            assertEquals(originalName,saved.base.attachment!!.name)
            var exported:android.net.Uri?=null
            val viewer=object:ContextWrapper(context) {
                override fun startActivity(intent:android.content.Intent) {
                    exported=intent.getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT)?.data
                }
            }
            openAttachmentExternally(viewer,hiddenReload,repo.identity.id,saved.base.attachment!!)
            val exportedUri=requireNotNull(exported)
            app.contentResolver.query(exportedUri,arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),null,null,null)!!.use {
                assertTrue(it.moveToFirst()); assertEquals(originalName,it.getString(0))
            }
            assertArrayEquals(image.readBytes(),app.contentResolver.openInputStream(exportedUri)!!.use { it.readBytes() })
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
