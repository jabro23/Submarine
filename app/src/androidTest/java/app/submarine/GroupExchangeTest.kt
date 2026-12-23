package app.submarine

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.util.Base64
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.data.EncryptedFiles
import app.submarine.data.HistoryStore
import app.submarine.data.ProfileArchive
import app.submarine.data.ProfileGroup
import app.submarine.data.RouterBotProfile
import app.submarine.net.Identity
import app.submarine.net.DirectTransport
import app.submarine.net.DiskMailbox
import app.submarine.net.DiskTransport
import app.submarine.net.GroupBlobKey
import app.submarine.net.SHARED_GROUP_MIN_SIZE
import app.submarine.net.SharedGroupFeed
import app.submarine.net.SharedGroupPost
import app.submarine.net.TextHistoryEntry
import app.submarine.net.digest
import app.submarine.ui.GroupPage
import app.submarine.ui.GroupComposeState
import app.submarine.ui.rememberGroupPacketHistory
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class GroupExchangeTest {
    @Test fun knownGroupRouteIsAvailableOnRepeatedEntry() = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"group-route-entry-").toFile()
        val alias="group-route-entry-${newId()}"
        val context=object:ContextWrapper(app) {
            override fun getFilesDir()=root
            override fun getDatabasePath(name:String)=File(root,name)
        }
        try {
            val repo=Repository(context,Identity(alias)).also { it.load(); it.finishProfile("Reader","",null) }
            val self=repo.identity.id
            val peer="a".repeat(64)
            val groupId=newId()
            val line=GroupLine(newId(),self,"Reader","Есть",1_000L)
            val packet=Event(chatId=peer,origin=self,kind=Kind.GROUP,text=codec.encodeToString(GroupWire.serializer(),
                GroupWire("meshLine",groupId,line=line)))
            val state=VaultState(groups=listOf(SubGroup(groupId,self,"Route entry",setOf(self,peer),lines=listOf(line))),
                events=listOf(packet),delivered=setOf(packet.id),messageRoutes=mapOf(packet.id to MessageRoute.DISK))
            val open=mutableStateOf(false)
            val prepared=java.util.concurrent.CountDownLatch(1)
            val routeLabel=app.getString(R.string.through_yandex_disk)
            fun find(node:android.view.accessibility.AccessibilityNodeInfo?,label:String):android.view.accessibility.AccessibilityNodeInfo? {
                if(node==null) return null
                if(node.isVisibleToUser && (node.text?.toString()==label || node.contentDescription?.toString()==label)) return node
                for(i in 0 until node.childCount) find(node.getChild(i),label)?.let { return it }
                return null
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                    val packets=rememberGroupPacketHistory(state.events,self)
                    if(packets.value!=null) androidx.compose.runtime.SideEffect { prepared.countDown() }
                    if(open.value) GroupPage(repo,state,groupId,open={},save={},forward={},embedded=true,
                        preparedPackets=packets,close={})
                } } }
                assertTrue(prepared.await(5,java.util.concurrent.TimeUnit.SECONDS))
                repeat(3) {
                    scenario.onActivity { open.value=true }
                    var appeared=false
                    for(attempt in 0 until 80) {
                        if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                        val rootNode=ins.uiAutomation.rootInActiveWindow
                        if(find(rootNode,line.text)!=null) {
                            assertNotNull("The saved transport must already be visible when the message appears",find(rootNode,routeLabel))
                            appeared=true
                            break
                        }
                        android.os.SystemClock.sleep(25)
                    }
                    assertTrue("Group history did not appear",appeared)
                    scenario.onActivity { open.value=false }
                    ins.waitForIdleSync()
                }
            }
        } finally {
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }

    @Test fun inactiveGroupPreservesUnreadUntilOpeningAndKeepsHistoryInPlace() = runBlocking {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val app=instrumentation.targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"group-entry-").toFile()
        val alias="group-entry-${newId()}"
        val context=object:ContextWrapper(app) {
            override fun getFilesDir()=root
            override fun getDatabasePath(name:String)=File(root,name)
        }
        try {
            val seed=Repository(context,Identity(alias)).also { it.load(); it.finishProfile("Reader","",null) }
            val admin="a".repeat(64)
            val groupId=newId()
            val rows=List(24) { GroupLine(newId(),admin,"Admin","Group entry sample $it",1_000L+it) }
            val tail=rows.last()
            val history=HistoryStore(context,EncryptedFiles(context))
            val group=SubGroup(groupId,admin,"Group entry",setOf(admin,seed.identity.id),lines=rows)
            history.save(checkNotNull(history.load()).copy(groups=listOf(group),groupUnread=mapOf(groupId to setOf(tail.id))))
            val repo=Repository(context,Identity(alias)).also { it.load() }
            val active=mutableStateOf(false)
            val automation=instrumentation.uiAutomation
            fun find(node:android.view.accessibility.AccessibilityNodeInfo?):android.graphics.Rect? {
                if(node==null) return null
                if(node.isVisibleToUser && node.text?.toString()?.contains(tail.text)==true) {
                    return android.graphics.Rect().also(node::getBoundsInScreen)
                }
                for(i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
                return null
            }
            fun tailBounds():android.graphics.Rect {
                repeat(80) {
                    if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
                    find(automation.rootInActiveWindow)?.let { return it }
                    android.os.SystemClock.sleep(50)
                }
                error("The last group message is missing")
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        val state=repo.state.collectAsState().value
                        GroupPage(repo,state,groupId,open={},save={},forward={},embedded=true,active=active.value,close={})
                    }
                } }
                val before=tailBounds()
                automation.waitForIdle(400,5_000)
                assertEquals("A group behind another panel must keep its unread messages",
                    setOf(tail.id),repo.state.value.groupUnread[groupId])
                scenario.onActivity { active.value=true }
                withTimeout(5_000) { repo.state.first { tail.id !in it.groupUnread[groupId].orEmpty() } }
                assertEquals("Marking the last message as read must not move it",before,tailBounds())
            }
        } finally {
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }

    @Test fun groupAllowsOneHundredMembersAndRejectsAnExtraInvitation() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"group-capacity-").toFile()
        val aliases=mutableListOf<String>()
        suspend fun client(name:String):Repository {
            val directory=File(root,name).apply { mkdir() }
            val alias="group-capacity-${newId()}".also(aliases::add)
            return Repository(object:ContextWrapper(app) {
                override fun getFilesDir()=directory
                override fun getDatabasePath(name:String)=File(directory,name)
            },Identity(alias)).also { it.load(); it.finishProfile(name,"",null) }
        }
        try {
            val admin=client("Admin")
            val guest=client("Guest")
            val targets=List(GROUP_SIZE_LIMIT-1) { digest("guest-$it".encodeToByteArray()) }.toSet()
            val contacts=targets+guest.identity.id
            for(id in contacts) admin.addPeer(Invitation(fingerprint=id,name="Member",hosts=listOf("localhost")),"localhost")
            guest.addPeer(Invitation(fingerprint=admin.identity.id,name="Admin",hosts=listOf("localhost")),"localhost")
            assertTrue(runCatching { admin.createGroup("Over capacity",contacts) }.isFailure)
            admin.createGroup("Capacity",targets)
            val group=admin.state.value.groups.single()
            assertEquals(GROUP_SIZE_LIMIT,group.members.size+group.pending.size)
            assertTrue(runCatching { admin.inviteGroupMembers(group.id,setOf(guest.identity.id)) }.isFailure)

            suspend fun deliver(wire:GroupWire) {
                val event=Event(kind=Kind.GROUP,chatId=guest.identity.id,origin=admin.identity.id,
                    text=codec.encodeToString(GroupWire.serializer(),wire))
                guest.receive(admin.identity.id,Packet(name="Admin",status="",event=event))
            }
            deliver(GroupWire("invite",group.id,"Capacity"))
            val members=(targets-targets.first())+guest.identity.id+admin.identity.id
            val names=members.associateWith { "\"".repeat(32) }
            val roster=GroupWire("roster",group.id,members=members,version=1,author=codec.encodeToString(names))
            assertTrue(codec.encodeToString(GroupWire.serializer(),roster).length>16_000)
            deliver(roster)
            assertEquals(members,guest.state.value.groups.single().members)
            assertEquals(names,guest.state.value.groups.single().memberNames)
            deliver(roster.copy(version=2,members=members+targets.first()))
            assertEquals(GROUP_SIZE_LIMIT,guest.state.value.groups.single().members.size)
        } finally {
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); aliases.forEach(::deleteEntry) }
        }
    }

    @Test fun negotiatedGroupDeliverySendsFilesAndReactionsWithoutAdminRelay() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"group-delivery-").toFile()
        val aliases=mutableListOf<String>()
        suspend fun client(name:String):Repository {
            val directory=File(root,name).apply { mkdirs() }
            val alias="group-delivery-${newId()}".also(aliases::add)
            return Repository(object:ContextWrapper(app){
                override fun getFilesDir()=directory
                override fun getDatabasePath(name:String)=File(directory,name)
            },Identity(alias)).also {
                it.load()
                it.finishProfile(name,"",null)
                it.configureDisk("app:/submarine-${newId()}","https://disk.yandex.ru/d/test-$name")
            }
        }
        fun outgoing(from:Repository,to:Repository,op:String):Event = from.state.value.events.last {
            it.origin==from.identity.id && it.chatId==to.identity.id && it.isGroupWire(op)
        }
        suspend fun deliver(from:Repository,to:Repository,op:String):String? {
            val event=outgoing(from,to,op)
            val data=event.attachment?.let { Base64.encodeToString(from.attachmentBytes(from.identity.id,it),Base64.NO_WRAP) }
            return to.receive(from.identity.id,Packet(name=from.state.value.name,status="",event=event,data=data)).acknowledgment
        }
        try {
            val admin=client("Admin")
            val alice=client("Alice")
            val bob=client("Bob")
            for(member in listOf(alice,bob)) {
                admin.addPeer(admin.parseInvitation(member.invitation()),"")
                member.addPeer(member.parseInvitation(admin.invitation()),"")
            }
            admin.createGroup("Test",setOf(alice.identity.id,bob.identity.id))
            val group=admin.state.value.groups.single().id
            for(member in listOf(alice,bob)) {
                deliver(admin,member,"invite")
                if(member===alice) {
                    val notice=admin.state.value.events.last {
                        it.kind==Kind.MESSAGE && it.chatId==alice.identity.id && groupInvitationPreview(it.text)?.id==group
                    }
                    alice.receive(admin.identity.id,Packet(name=admin.state.value.name,status="",event=notice))
                    val invitation=messages(alice.state.value,admin.identity.id,alice.identity.id).single { it.base.id==notice.id }
                    assertEquals(group,alice.state.value.pendingGroupInvitation(invitation,alice.identity.id)?.id)
                    assertTrue(runCatching { alice.respondToGroupInvitation(bob.identity.id,group,accept=true,messageId=notice.id) }.isFailure)
                    alice.respondToGroupInvitation(admin.identity.id,group,accept=true,messageId=notice.id)
                    assertNull(alice.state.value.pendingGroupInvitation(invitation,alice.identity.id))
                    assertTrue(runCatching { alice.respondToGroupInvitation(admin.identity.id,group,accept=true,messageId=notice.id) }.isFailure)
                    alice.groupAction(group,"join")
                    assertEquals(1,alice.state.value.events.count { it.origin==alice.identity.id && it.isGroupWire("join") })
                } else {
                    val notice=admin.state.value.events.last {
                        it.kind==Kind.MESSAGE && it.chatId==bob.identity.id && groupInvitationPreview(it.text)?.id==group
                    }
                    bob.receive(admin.identity.id,Packet(name=admin.state.value.name,status="",event=notice))
                    bob.respondToGroupInvitation(admin.identity.id,group,accept=false,messageId=notice.id)
                    assertTrue(bob.state.value.groups.single().closed)
                    deliver(bob,admin,"declineInvite")
                    assertTrue(bob.identity.id !in admin.state.value.groups.single().pending)
                    admin.inviteGroupMembers(group,setOf(bob.identity.id))
                    deliver(admin,bob,"invite")
                    assertTrue(!bob.state.value.groups.single().closed)
                    bob.groupAction(group,"join")
                }
                deliver(member,admin,"join")
            }
            // The new offer can arrive before the familiar membership packet.
            deliver(admin,alice,"meshRoster")
            for(member in listOf(alice,bob)) deliver(admin,member,"roster")
            deliver(admin,bob,"meshRoster")
            alice.setGroupNoAdminRelay(group,true)
            val queuedBefore=alice.state.value.outbox
            assertTrue(runCatching { alice.sendGroup(group,"Private while routes are pending",emptyList()) }.isFailure)
            assertEquals(queuedBefore,alice.state.value.outbox)
            assertTrue(ProfileGroup(alice.state.value.groups.single()).restore().noAdminRelay)
            alice.setGroupNoAdminRelay(group,false)
            alice.sendGroup(group,"Legacy until all members confirm",emptyList())
            val legacy=outgoing(alice,admin,"say")
            assertTrue(runCatching { alice.setGroupNoAdminRelay(group,true) }.isFailure)
            if(!BuildConfig.GROUP_BOT) alice.acknowledge(legacy)
            suspend fun enableBotCommand(client:Repository) {
                val definition=File(root,"group-bot.json")
                definition.writeText(codec.encodeToString(ChatMacro.serializer(),
                    ChatMacro("Проверка","/botcheck","☢️ Проверка\n\n12 мкР/ч",direct=false,groups=true)))
                client.enableChatMacro(client.importChatMacro(android.net.Uri.fromFile(definition)),true)
            }
            if(BuildConfig.GROUP_BOT) {
                enableBotCommand(bob)
                deliver(alice,admin,"say")
                deliver(admin,bob,"line")
                assertFalse(bob.state.value.events.any { it.origin==bob.identity.id && it.isGroupWire("say") })
                alice.sendGroup(group,"/botcheck",emptyList())
                deliver(alice,admin,"say")
                deliver(admin,bob,"line")
                deliver(admin,bob,"line")
                val replies=bob.state.value.events.filter { it.origin==bob.identity.id && it.isGroupWire("say") }
                assertEquals(1,replies.size)
                assertEquals("☢️ Проверка\n\n12 мкР/ч",codec.decodeFromString<GroupWire>(replies.single().text).value)
                assertFalse(bob.state.value.events.any { it.origin==bob.identity.id && it.isGroupWire("meshReady") })
                val photo=File(root,"bot-avatar.png")
                val bitmap=Bitmap.createBitmap(2,2,Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(android.graphics.Color.CYAN)
                    photo.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }
                } finally { bitmap.recycle() }
                val avatar=bob.avatarImage(android.net.Uri.fromFile(photo))
                bob.profile("Bob","",avatar)
                assertEquals(avatar,bob.state.value.avatar)
                val joined=bob.state.value.groups.single()
                val fixture=RouterBotProfile(bob.identity.id,bob.identity.transferable(),byteArrayOf(-1,1),
                    bob.state.value.name,"","dGVzdC1pY29u",bob.state.value.peers.first { it.id==admin.identity.id },
                    ProfileGroup(joined),bob.state.value.diskPath,"test-token-not-a-credential",System.currentTimeMillis(),bob.state.value.avatar)
                File(app.cacheDir,"bot-format-test.sbot").outputStream().use {
                    ProfileArchive.writeBot(fixture,"format-test-2026".toCharArray(),it)
                }
                return@runBlocking
            }
            val impostor=GroupWire("meshRouteRelay",group,alice.invitation(),members=admin.state.value.groups.single().members,
                version=System.currentTimeMillis(),author=bob.identity.id)
            alice.receive(admin.identity.id,Packet(name="Admin",status="",event=Event(chatId=alice.identity.id,
                origin=admin.identity.id,kind=Kind.GROUP,text=codec.encodeToString(GroupWire.serializer(),impostor))))
            assertNull(alice.state.value.groups.single().groupDiskPeer(alice.identity.id,bob.identity.id))
            alice.groupContact(group,bob.identity.id,false)
            val queuedContact=outgoing(alice,admin,"contactAsk")
            assertTrue(queuedContact.id in alice.state.value.outbox)
            alice.acknowledge(queuedContact)
            assertTrue(bob.identity.id in alice.state.value.groups.single().requestedContacts)
            for(member in listOf(alice,bob)) deliver(member,admin,"meshRoute")
            for(member in listOf(alice,bob)) deliver(admin,member,"meshRouteRelay")
            deliver(bob,alice,"meshRouteAck")
            deliver(alice,bob,"meshRouteAck")
            val directContact=outgoing(alice,bob,"contactAsk")
            assertFalse(queuedContact.id in alice.state.value.outbox)
            assertTrue(directContact.id in alice.state.value.outbox)
            assertEquals(codec.decodeFromString<GroupWire>(queuedContact.text).value,codec.decodeFromString<GroupWire>(directContact.text).value)
            for(member in listOf(alice,bob)) deliver(member,admin,"meshReady")
            for(member in listOf(alice,bob)) deliver(admin,member,"meshActive")
            admin.recheckGroupRoutes(group)
            admin.recheckGroupRoutes(group)
            assertEquals(2,admin.state.value.outbox.mapNotNull(admin.state.value.events::eventById).count { it.isGroupWire("meshRouteRepair") })
            assertNotNull(deliver(admin,alice,"meshRouteRepair"))
            val refreshedRoute=outgoing(alice,admin,"meshRoute")
            assertEquals("requestRoutes",codec.decodeFromString<GroupWire>(refreshedRoute.text).author)
            assertNotNull(deliver(alice,admin,"meshRoute"))
            assertEquals(listOf(admin.identity.id),alice.state.value.peers.map { it.id })
            assertEquals(listOf(admin.identity.id),bob.state.value.peers.map { it.id })
            alice.setGroupNoAdminRelay(group,true)
            val bobRoute=alice.state.value.groupDiskPeers(alice.identity.id).single { it.id==bob.identity.id }
            val aliceRoute=bob.state.value.groupDiskPeers(bob.identity.id).single { it.id==alice.identity.id }
            val privateEvent=Event(origin=alice.identity.id,chatId=bob.identity.id,text="Personal message outside group")
            assertNull(bob.receive(alice.identity.id,Packet(name="Alice",status="",event=privateEvent)).acknowledgment)
            assertFalse(bob.state.value.events.any { it.id==privateEvent.id })
            val encrypted=alice.cloudCrypto.encrypt(bobRoute,byteArrayOf(1,2,3))
            assertArrayEquals(byteArrayOf(1,2,3),bob.cloudCrypto.decrypt(aliceRoute,encrypted))

            val mailbox=DiskParallelDeliveryTest.MemoryMailbox(listOf(admin,alice,bob)
                .associate { it.state.value.diskUrl to it.state.value.diskPath })
            val aliceContext=object:ContextWrapper(app){override fun getFilesDir()=File(root,"Alice")}
            val bobContext=object:ContextWrapper(app){override fun getFilesDir()=File(root,"Bob")}
            val aliceTransport=DiskTransport(aliceContext,alice,DirectTransport(alice),mailbox)
            val bobTransport=DiskTransport(bobContext,bob,DirectTransport(bob),mailbox)
            try {
                for((sender,text) in listOf(alice to "Alice without admin",bob to "Bob without admin")) {
                    sender.sendGroup(group,text,emptyList())
                }
                kotlinx.coroutines.withTimeout(20_000) {
                    repeat(5) {
                        aliceTransport.syncOnce()
                        bobTransport.syncOnce()
                    }
                }
                assertTrue(bob.state.value.groups.single().lines.any { it.text=="Alice without admin" })
                assertTrue(alice.state.value.groups.single().lines.any { it.text=="Bob without admin" })
                assertFalse(admin.state.value.groups.single().lines.any { it.text.endsWith("without admin") })
                assertFalse(outgoing(alice,bob,"meshLine").id in alice.state.value.outbox)
                assertFalse(outgoing(bob,alice,"meshLine").id in bob.state.value.outbox)
                assertEquals(listOf(alice.identity.id),bob.state.value.groups.single().pendingContactApplicants())
                assertFalse(admin.state.value.events.any { it.isGroupWire("contactAsk") })
                bob.groupContact(group,alice.identity.id,true)
                val directAcceptance=outgoing(bob,alice,"contactAccept")
                assertTrue(directAcceptance.id in bob.state.value.outbox)
                kotlinx.coroutines.withTimeout(20_000) {
                    repeat(5) { bobTransport.syncOnce(); aliceTransport.syncOnce() }
                }
                assertTrue(alice.state.value.peers.any { it.id==bob.identity.id })
                assertTrue(bob.state.value.peers.any { it.id==alice.identity.id })
                assertFalse(bob.identity.id in alice.state.value.groups.single().requestedContacts)
                val delayedRelay=codec.decodeFromString<GroupWire>(queuedContact.text).copy(author=alice.identity.id)
                bob.receive(admin.identity.id,Packet(name="Admin",status="",event=Event(chatId=bob.identity.id,
                    origin=admin.identity.id,kind=Kind.GROUP,text=codec.encodeToString(GroupWire.serializer(),delayedRelay))))
                assertTrue(bob.state.value.groups.single().pendingContactApplicants().isEmpty())
                alice.removePeer(bob.identity.id,history=false)
                bob.removePeer(alice.identity.id,history=false)
                bob.groupContact(group,alice.identity.id,false)
                assertNotNull(deliver(bob,alice,"contactAsk"))
                assertEquals(listOf(bob.identity.id),alice.state.value.groups.single().pendingContactApplicants())
                alice.declineGroupContact(group,bob.identity.id)
                assertNotNull(deliver(alice,bob,"contactDecline"))
                assertFalse(alice.identity.id in bob.state.value.groups.single().requestedContacts)
            } finally {
                aliceTransport.stopAndJoin()
                bobTransport.stopAndJoin()
            }

            val source=File(root,"group-file.txt").apply { writeText("One encrypted group attachment") }
            val attachment=alice.importFile(android.net.Uri.fromFile(source))
            alice.sendGroup(group,"Without the administrator",listOf(attachment))
            val toBob=outgoing(alice,bob,"meshLine")
            val toAdmin=outgoing(alice,admin,"meshLine")
            val wire=codec.decodeFromString<GroupWire>(toBob.text)
            assertEquals(wire.line?.id,codec.decodeFromString<GroupWire>(toAdmin.text).line?.id)
            assertNotEquals(toBob.id,toAdmin.id)
            val lineId=requireNotNull(wire.line).id
            val key=GroupBlobKey.create()
            val ciphertext=key.encrypt(group,lineId,alice.identity.id,attachment,source.readBytes())
            assertArrayEquals(source.readBytes(),key.decrypt(group,lineId,alice.identity.id,attachment,ciphertext))
            assertThrows(Exception::class.java) { key.decrypt(group,newId(),alice.identity.id,attachment,ciphertext) }
            assertThrows(Exception::class.java) { GroupBlobKey.create().decrypt(group,lineId,alice.identity.id,attachment,ciphertext) }
            assertEquals(toBob.id,deliver(alice,bob,"meshLine"))
            assertEquals(toBob.id,deliver(alice,bob,"meshLine"))
            val remote=bob.state.value.groups.single().lines.single { it.id==lineId }
            assertArrayEquals(source.readBytes(),bob.attachmentBytes(remote.attachmentOwner(bob.state.value.groups.single()),remote.attachment!!))
            assertFalse(alice.acknowledgeDiskReceipts(admin.identity.id,listOf(toBob.id)))
            assertTrue(alice.acknowledgeDiskReceipts(bob.identity.id,listOf(toBob.id)))
            assertFalse(toBob.id in alice.state.value.outbox)
            assertEquals(MessageRoute.DISK,alice.state.value.messageRoutes[toBob.id])
            assertTrue(admin.state.value.groups.single().lines.none { it.id==lineId })

            bob.groupAction(group,"react","👍",lineId)
            deliver(bob,alice,"meshReaction")
            deliver(bob,alice,"meshReaction")
            assertEquals("👍",alice.state.value.groups.single().reactions[lineId]?.get(bob.identity.id))

            val newcomer=client("Newcomer")
            admin.addPeer(admin.parseInvitation(newcomer.invitation()),"")
            newcomer.addPeer(newcomer.parseInvitation(admin.invitation()),"")
            admin.inviteGroupMembers(group,setOf(newcomer.identity.id))
            deliver(admin,newcomer,"invite")
            newcomer.groupAction(group,"join")
            deliver(newcomer,admin,"join")
            val directory=admin.state.value.events.filter {
                it.chatId==newcomer.identity.id && it.isGroupWire("meshRouteRelay")
            }
            assertEquals(setOf(alice.identity.id,bob.identity.id),
                directory.map { codec.decodeFromString<GroupWire>(it.text).author }.toSet())
            deliver(admin,alice,"meshMembership")
            val forwarded=outgoing(alice,bob,"meshMembership")
            val certified=codec.decodeFromString<GroupWire>(forwarded.text)
            val forged=certified.copy(version=certified.version+1)
            bob.receive(alice.identity.id,Packet(name="Alice",status="",event=forwarded.copy(
                id=newId(),text=codec.encodeToString(GroupWire.serializer(),forged))))
            assertFalse(newcomer.identity.id in bob.state.value.groups.single().members)
            assertEquals(forwarded.id,deliver(alice,bob,"meshMembership"))
            assertTrue(newcomer.identity.id in bob.state.value.groups.single().members)
            val beforeNewcomer=alice.state.value.outbox
            val blocked=runCatching { alice.sendGroup(group,"Private while newcomer syncs",emptyList()) }.exceptionOrNull()
            assertTrue(blocked is app.submarine.data.GroupRouteNotReady)
            assertEquals(beforeNewcomer,alice.state.value.outbox)
            alice.setGroupNoAdminRelay(group,false)

            // Compatibility mode keeps established routes running while the newcomer synchronizes.
            alice.sendGroup(group,"Direct while newcomer syncs",emptyList())
            val directWhileJoining=outgoing(alice,bob,"meshLine")
            val mixedRelay=outgoing(alice,admin,"say")
            val mixedLine=codec.decodeFromString<GroupWire>(directWhileJoining.text).line!!
            assertEquals(mixedLine.id,groupLineId(mixedRelay))
            deliver(alice,bob,"meshLine")
            assertEquals("Direct while newcomer syncs",bob.state.value.groups.single().lines.last { !it.system }.text)
            deliver(alice,admin,"say")
            val relayRecipients=admin.state.value.events.filter { event ->
                event.origin==admin.identity.id && event.isGroupWire("line") &&
                    codec.decodeFromString<GroupWire>(event.text).line?.id==mixedLine.id
            }.map { it.chatId }.toSet()
            assertEquals(setOf(newcomer.identity.id),relayRecipients)
            deliver(admin,newcomer,"meshMembership")
            for(route in directory) newcomer.receive(admin.identity.id,Packet(name="Admin",status="",event=route))
            assertNotNull(newcomer.state.value.groups.single().groupDiskPeer(newcomer.identity.id,alice.identity.id))
            assertNotNull(newcomer.state.value.groups.single().groupDiskPeer(newcomer.identity.id,bob.identity.id))
            deliver(admin,newcomer,"line")
            deliver(newcomer,admin,"meshRoute")
            deliver(admin,alice,"meshRouteRelay")
            deliver(newcomer,alice,"meshRouteAck")
            deliver(alice,newcomer,"meshRouteAck")
            alice.sendGroup(group,"Newcomer now receives directly",emptyList())
            deliver(alice,newcomer,"meshLine")
            assertTrue(newcomer.state.value.groups.single().lines.any { it.text=="Newcomer now receives directly" })

            admin.groupAction(group,"kick",bob.identity.id)
            deliver(admin,alice,"meshMembership")
            assertFalse(toBob.id in alice.state.value.outbox)
            assertFalse(alice.state.value.groupDiskPeers(alice.identity.id).any { it.id==bob.identity.id })
            alice.sendGroup(group,"Fallback during roster change",emptyList())
            assertEquals("Fallback during roster change",codec.decodeFromString<GroupWire>(outgoing(alice,admin,"say").text).value)
        } finally {
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); aliases.forEach(::deleteEntry) }
        }
    }

    @Test fun largeGroupUploadsOneEncryptedPostForTwoReadyPeers() = verifySharedFeed(SHARED_GROUP_MIN_SIZE)

    @Test fun smallGroupUploadsOneEncryptedPostForTwoHybridPeers() = verifySharedFeed(3)

    private fun verifySharedFeed(groupSize:Int) = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"group-shared-feed-").toFile()
        val aliases=mutableListOf<String>()
        try {
            val clients=(1..groupSize).map { index ->
                val name="Feed-$index"
                val directory=File(root,name).apply { mkdirs() }
                val alias="group-feed-${newId()}".also(aliases::add)
                val isolated=object:ContextWrapper(app) {
                    override fun getFilesDir()=directory
                    override fun getDatabasePath(name:String)=File(directory,name)
                }
                isolated to Repository(isolated,Identity(alias)).also {
                    it.load()
                    it.finishProfile(name,"",null)
                    it.configureDisk("app:/submarine-${newId()}","https://disk.yandex.ru/d/$name")
                }
            }
            val admin=clients.first().second
            val members=clients.drop(1).map { it.second }
            suspend fun transfer(from:Repository,to:Repository,op:String) {
                val event=from.state.value.events.last {
                    it.origin==from.identity.id && it.chatId==to.identity.id && it.isGroupWire(op)
                }
                assertEquals(event.id,to.receive(from.identity.id,Packet(name=from.state.value.name,status="",event=event)).acknowledgment)
            }
            for(member in members) {
                admin.addPeer(admin.parseInvitation(member.invitation()),"")
                member.addPeer(member.parseInvitation(admin.invitation()),"")
            }
            admin.createGroup("Shared feed",members.mapTo(hashSetOf()) { it.identity.id })
            val group=admin.state.value.groups.single().id
            for(member in members) {
                transfer(admin,member,"invite")
                member.groupAction(group,"join")
                transfer(member,admin,"join")
            }
            val ready=members.take(2)
            for(member in ready) {
                transfer(admin,member,"roster")
                transfer(member,admin,"meshRouteAck")
                transfer(admin,member,"meshRouteAck")
            }
            val expectedReady=ready.mapTo(hashSetOf()) { it.identity.id }
            assertEquals(expectedReady,admin.state.value.groups.single().sharedFeedPeers)
            assertEquals(expectedReady,admin.state.value.groups.single().hybridFeedPeers)
            val memory=DiskParallelDeliveryTest.MemoryMailbox(clients.associate {
                it.second.state.value.diskUrl to it.second.state.value.diskPath
            })
            val uploads=java.util.concurrent.atomic.AtomicInteger()
            val groupUploadStarted=kotlinx.coroutines.CompletableDeferred<Unit>()
            val allowGroupUpload=kotlinx.coroutines.CompletableDeferred<Unit>()
            val groupReadStarted=kotlinx.coroutines.CompletableDeferred<Unit>()
            val allowGroupRead=kotlinx.coroutines.CompletableDeferred<Unit>()
            val mailbox=object:DiskMailbox by memory {
                override suspend fun upload(path:String,bytes:ByteArray) {
                    if("/group-feed/" in path) {
                        groupUploadStarted.complete(Unit)
                        allowGroupUpload.await()
                        uploads.incrementAndGet()
                    }
                    memory.upload(path,bytes)
                }
            }
            val slowReader=object:DiskMailbox by mailbox {
                override suspend fun listRecentGroupPosts(publicUrl:String,path:String,cutoff:Long,onFile:(String,String)->Unit):List<String> {
                    if(publicUrl==admin.state.value.diskUrl) {
                        groupReadStarted.complete(Unit)
                        allowGroupRead.await()
                    }
                    val publishedAt=java.time.Instant.now().minus(java.time.Duration.ofDays(4))
                    if(publishedAt.toEpochMilli()<cutoff) return emptyList()
                    return mailbox.listRecentGroupPosts(publicUrl,path,0L) { file,_ -> onFile(file,publishedAt.toString()) }
                }
            }
            val transports=clients.take(3).mapIndexed { index,(context,repo) ->
                DiskTransport(context,repo,DirectTransport(repo),if(index==1) slowReader else mailbox)
            }
            try {
                val text="Shared group message sent once"
                admin.sendGroup(group,text,emptyList())
                val directIds=admin.state.value.events.filter { it.origin==admin.identity.id && it.isGroupWire("meshLine") }
                    .mapTo(hashSetOf()) { it.id }
                assertEquals(2,directIds.size)
                val receiver=ready.first()
                val personal="Personal message while the shared feed is stalled"
                admin.send(receiver.identity.id,personal)
                val personalId=messages(admin.state.value,receiver.identity.id,admin.identity.id).single { it.text==personal }.base.id
                kotlinx.coroutines.withTimeout(45_000) {
                    kotlinx.coroutines.coroutineScope {
                        val sending=launch { transports.first().syncOnce() }
                        try {
                            groupUploadStarted.await()
                            withTimeout(5_000) { transports[0].uploaded.first { personalId in it } }
                            assertFalse("Group publication is still blocked",sending.isCompleted)
                        } finally { allowGroupUpload.complete(Unit) }
                        sending.join()
                    }
                    assertEquals(1,uploads.get())
                    val url=admin.state.value.diskUrl
                    val postName=memory.list(url,"/group-feed").single()
                    val posted=codec.decodeFromString<SharedGroupPost>(memory.download(url,"/group-feed/$postName").decodeToString())
                    assertEquals(2,posted.tickets.size)
                    assertFalse(posted.body.contains(text))
                    val senderForReceiver=receiver.state.value.peers.single()
                    val changedBody=(if(posted.body.first()=='A') "B" else "A")+posted.body.drop(1)
                    assertThrows(Exception::class.java) {
                        SharedGroupFeed.open(receiver.cloudCrypto,senderForReceiver,receiver.identity.id,
                            postName.removeSuffix(".bin"),posted.copy(body=changedBody))
                    }
                    val outsider=members.getOrNull(2)
                    val outsiderId=outsider?.identity?.id ?: newId()
                    val outsiderCrypto=outsider?.cloudCrypto ?: receiver.cloudCrypto
                    val sender=outsider?.state?.value?.peers?.single() ?: senderForReceiver
                    assertNull(SharedGroupFeed.open(outsiderCrypto,sender,outsiderId,postName.removeSuffix(".bin"),posted))
                    kotlinx.coroutines.coroutineScope {
                        val receiving=launch { transports[1].syncOnce() }
                        try {
                            groupReadStarted.await()
                            withTimeout(5_000) {
                                receiver.state.first { state ->
                                    messages(state,admin.identity.id,receiver.identity.id).any { it.text==personal }
                                }
                            }
                            assertFalse(receiver.state.value.groups.single().lines.any { it.text==text })
                        } finally { allowGroupRead.complete(Unit) }
                        receiving.join()
                    }
                    repeat(6) { transports.forEach { it.syncOnce() } }
                    assertTrue(ready.all { member -> member.state.value.groups.single().lines.any { it.text==text } })
                    assertTrue(directIds.none { it in admin.state.value.outbox })
                    val sentLine=admin.state.value.groups.single { it.id==group }.lines.single { it.text==text }
                    val sentPackets=groupLinePackets(admin.state.value.events,group,admin.identity.id).getValue(sentLine.id)
                    assertEquals(DeliveryStage.DELIVERED,groupDelivery(sentPackets,transports[0].uploaded.value,admin.state.value.delivered))
                    assertEquals(1,uploads.get())
                }
            } finally {
                allowGroupUpload.complete(Unit)
                allowGroupRead.complete(Unit)
                transports.forEach { it.stopAndJoin() }
            }
        } finally {
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
            java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null); aliases.forEach(::deleteEntry) }
        }
    }

    @Test fun profileArchiveRestoresAdminGroupWithoutMessages() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"group-profile-").toFile()
        suspend fun client(label:String):Repository {
            val directory=File(root,label).apply { mkdirs() }
            val context=object:ContextWrapper(app) { override fun getFilesDir()=directory }
            return Repository(context,Identity("group-profile-"+label)).also { it.load() }
        }
        try {
            val admin=client("admin")
            val member=client("member")
            admin.finishProfile("Admin","",null)
            member.finishProfile("Member","",null)
            admin.configureDisk("app:/submarine-${newId()}","https://disk.yandex.ru/d/test-admin")
            member.configureDisk("app:/submarine-${newId()}","https://disk.yandex.ru/d/test-member")
            admin.addPeer(admin.parseInvitation(member.invitation()),"")
            admin.createGroup("Archived group",setOf(member.identity.id))
            val id=admin.state.value.groups.single().id
            admin.sendGroup(id,"Text before export",emptyList())
            val file=File(root,"profile.submarine")
            val uri=android.net.Uri.fromFile(file)
            assertEquals(1,admin.exportProfile(uri,"test password".toCharArray()))
            val restored=client("restore")
            restored.importProfile(uri,"test password".toCharArray())
            val reopened=client("restore")
            val group=reopened.state.value.groups.single()
            assertEquals(id,group.id)
            assertEquals(reopened.identity.id,group.admin)
            assertEquals(setOf(member.identity.id),group.pending)
            assertTrue(group.lines.isEmpty())
        } finally {
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }

    @Test fun contactRequestBetweenTwoMembersGoesThroughAdmin() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(app.cacheDir,"group-contact-"+newId()).apply { mkdirs() }
        suspend fun client(label:String):Repository {
            val dir=File(root,label).apply { mkdirs() }
            return Repository(object:ContextWrapper(app){override fun getFilesDir()=dir},Identity("group-contact-"+label)).also {
                it.load()
                it.profile(label,"")
                it.configureDisk("app:/submarine-test","https://disk.yandex.ru/d/test-"+label)
            }
        }
        try {
            val admin=client("admin")
            val alice=client("alice")
            val bob=client("bob")
            for(member in listOf(alice,bob)) {
                admin.addPeer(admin.parseInvitation(member.invitation()),"")
                member.addPeer(member.parseInvitation(admin.invitation()),"")
            }
            val group=run {
                admin.createGroup("Group",setOf(alice.identity.id))
                admin.state.value.groups.single().id
            }
            suspend fun deliver(from:Repository,to:Repository,op:String) {
                val event=from.state.value.events.last { it.chatId==to.identity.id && it.origin==from.identity.id &&
                    it.kind==Kind.GROUP && codec.decodeFromString<GroupWire>(it.text).op==op }
                to.receive(from.identity.id,Packet(name=from.state.value.name,status="",event=event))
            }
            for(member in listOf(alice,bob)) {
                if(member==bob) {
                    admin.inviteGroupMembers(group,setOf(alice.identity.id,bob.identity.id))
                    val queued=admin.state.value.outbox
                    admin.inviteGroupMembers(group,setOf(bob.identity.id))
                    assertEquals(queued,admin.state.value.outbox)
                    assertEquals(setOf(bob.identity.id),admin.state.value.groups.single().pending)
                }
                deliver(admin,member,"invite")
                member.groupAction(group,"join")
                deliver(member,admin,"join")
            }
            deliver(admin,alice,"roster")
            deliver(admin,bob,"roster")
            repeat(2) { deliver(admin,alice,"memberEvent") }
            assertEquals(listOf("Пользователь «bob» присоединился к группе."),
                alice.state.value.groups.single().lines.filter { it.system }.map { it.text })
            assertEquals("bob",alice.state.value.groups.single().memberNames[bob.identity.id])
            val historicalTime=System.currentTimeMillis()-60_000
            val historical=Event(chatId=admin.identity.id,origin=alice.identity.id,kind=Kind.GROUP,timestamp=historicalTime,
                text=codec.encodeToString(GroupWire.serializer(),GroupWire("say",group,"A previously delivered line")))
            val outbox=admin.state.value.outbox
            val rosterVersion=admin.state.value.groups.single().version
            admin.receive(alice.identity.id,Packet(name="alice",status="",event=historical),historicalTime+1000)
            admin.receive(alice.identity.id,Packet(name="alice",status="",event=historical),historicalTime+1000)
            assertEquals(outbox,admin.state.value.outbox)
            assertEquals(rosterVersion,admin.state.value.groups.single().version)
            assertEquals(historicalTime,admin.state.value.groups.single().lines.single { it.text=="A previously delivered line" }.time)
            val sent=Event(chatId=alice.identity.id,origin=admin.identity.id,text="Sent directly",timestamp=historicalTime)
            val received=Event(chatId=alice.identity.id,origin=alice.identity.id,text="Received directly",timestamp=historicalTime+1)
            val backup=listOf(TextHistoryEntry(sent,sent.timestamp),TextHistoryEntry(received,received.timestamp))
            assertEquals(2,admin.restoreDiskHistoryBatch(alice.identity.id,backup))
            assertEquals(0,admin.restoreDiskHistoryBatch(alice.identity.id,backup))
            assertEquals(outbox,admin.state.value.outbox)
            assertTrue(sent.id in admin.state.value.delivered)
            assertTrue(received.id in admin.state.value.seen)
            val bytes="document from the backup".encodeToByteArray()
            val file=Attachment(newId(),"note.txt","text/plain",bytes.size,digest(bytes))
            val sentFile=Event(chatId=alice.identity.id,origin=admin.identity.id,attachment=file,timestamp=historicalTime+2)
            val fileBackup=listOf(TextHistoryEntry(sentFile,sentFile.timestamp))
            assertTrue(runCatching { admin.restoreDiskHistoryBatch(alice.identity.id,fileBackup,ByteArray(bytes.size)) }.isFailure)
            assertEquals(1,admin.restoreDiskHistoryBatch(alice.identity.id,fileBackup,bytes))
            assertArrayEquals(bytes,admin.attachmentBytes(admin.identity.id,file))
            assertEquals(outbox,admin.state.value.outbox)
            alice.groupContact(group,bob.identity.id,false)
            deliver(alice,admin,"contactAsk")
            deliver(admin,bob,"contactAsk")
            assertTrue(bob.state.value.peers.none { it.id==alice.identity.id })
            val pending=bob.state.value.groups.single()
            assertEquals(listOf(alice.identity.id),pending.pendingContactApplicants())
            assertEquals("alice",pending.contactApplicantName(alice.identity.id))
            bob.sendGroup(group,"Message to edit",emptyList())
            val editable=bob.state.value.groups.single().lines.last()
            val composer=GroupComposeState()
            val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
            fun nodes(node:android.view.accessibility.AccessibilityNodeInfo?):Sequence<android.view.accessibility.AccessibilityNodeInfo> = sequence {
                if(node!=null) {
                    yield(node)
                    for(i in 0 until node.childCount) yieldAll(nodes(node.getChild(i)))
                }
            }
            fun awaitLabel(label:String,bounds:android.graphics.Rect?=null):android.view.accessibility.AccessibilityNodeInfo {
                repeat(80) {
                    if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
                    nodes(automation.rootInActiveWindow).firstOrNull {
                        it.text?.contains(label)==true &&
                            (bounds==null || android.graphics.Rect().also(it::getBoundsInScreen)==bounds)
                    }?.let { return it }
                    android.os.SystemClock.sleep(100)
                }
                error("Missing group request label: $label. Visible labels: "+
                    nodes(automation.rootInActiveWindow).mapNotNull { it.text }.joinToString())
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        val state=bob.state.collectAsState().value
                        GroupPage(bob,state,group,open={},save={},forward={},composer=composer,close={})
                    }
                } }
                val requestTitle=app.getString(R.string.group_contact_request_from,"alice")
                awaitLabel(requestTitle)
                automation.waitForIdle(350,5_000)
                val beforeEdit=android.graphics.Rect().also(awaitLabel(requestTitle)::getBoundsInScreen)
                scenario.onActivity { composer.startEdit(editable) }
                awaitLabel(app.getString(R.string.ui_modify_the_communication))
                val cancel=awaitLabel(app.getString(R.string.ui_cancellation))
                assertTrue(generateSequence(cancel) { it.parent }.first { it.isClickable }
                    .performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
                val label=awaitLabel(requestTitle,beforeEdit)
                assertEquals(beforeEdit,android.graphics.Rect().also(label::getBoundsInScreen))
                val clickable=generateSequence(label) { it.parent }.first { it.isClickable }
                assertTrue(clickable.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
                awaitLabel(app.getString(R.string.group_accept_request))
                awaitLabel(app.getString(R.string.group_decline_contact_request))
            }
            assertTrue(runCatching { bob.declineGroupContact(group,alice.identity.id,"stale-request") }.isFailure)
            bob.declineGroupContact(group,alice.identity.id)
            deliver(bob,admin,"contactDecline")
            deliver(admin,alice,"contactDecline")
            assertFalse(alice.identity.id in bob.state.value.groups.single().contactRequests)
            assertFalse(bob.identity.id in alice.state.value.groups.single().requestedContacts)
            assertTrue(bob.state.value.peers.none { it.id==alice.identity.id })
            alice.groupContact(group,bob.identity.id,false)
            deliver(alice,admin,"contactAsk")
            deliver(admin,bob,"contactAsk")
            bob.groupContact(group,alice.identity.id,true)
            deliver(bob,admin,"contactAccept")
            deliver(admin,alice,"contactAccept")
            assertTrue(alice.state.value.peers.any { it.id==bob.identity.id })
            assertTrue(bob.state.value.peers.any { it.id==alice.identity.id })
            assertTrue(bob.state.value.groups.single().pendingContactApplicants().isEmpty())

            bob.renamePeer(alice.identity.id,"Alice local name")
            alice.removePeer(bob.identity.id,history=false)
            assertTrue(alice.state.value.peers.none { it.id==bob.identity.id })
            bob.groupContact(group,alice.identity.id,false)
            val queuedRetry=bob.state.value.outbox
            bob.groupContact(group,alice.identity.id,false)
            assertEquals(queuedRetry,bob.state.value.outbox)
            deliver(bob,admin,"contactAsk")
            deliver(admin,alice,"contactAsk")
            assertEquals(listOf(bob.identity.id),alice.state.value.groups.single().pendingContactApplicants())
            assertTrue(alice.state.value.peers.none { it.id==bob.identity.id })
            alice.groupContact(group,bob.identity.id,true)
            deliver(alice,admin,"contactAccept")
            deliver(admin,bob,"contactAccept")
            assertTrue(alice.state.value.peers.any { it.id==bob.identity.id })
            assertEquals("Alice local name",bob.state.value.peers.single { it.id==alice.identity.id }.localName)
            assertFalse(alice.identity.id in bob.state.value.groups.single().requestedContacts)

            alice.removePeer(bob.identity.id,history=true)
            alice.groupContact(group,bob.identity.id,false)
            deliver(alice,admin,"contactAsk")
            deliver(admin,bob,"contactAsk")
            assertEquals(listOf(alice.identity.id),bob.state.value.groups.single().pendingContactApplicants())
            bob.groupContact(group,alice.identity.id,true)
            deliver(bob,admin,"contactAccept")
            deliver(admin,alice,"contactAccept")
            assertTrue(alice.state.value.peers.any { it.id==bob.identity.id })
            assertEquals("Alice local name",bob.state.value.peers.single { it.id==alice.identity.id }.localName)
            alice.groupAction(group,"leave")
            deliver(alice,admin,"leave")
            deliver(admin,bob,"roster")
            deliver(admin,bob,"memberEvent")
            assertEquals("Пользователь «alice» покинул группу.",bob.state.value.groups.single().lines.last().text)
            admin.inviteGroupMembers(group,setOf(alice.identity.id))
            val invitation=admin.state.value.events.last { it.chatId==alice.identity.id && it.isGroupWire("invite") }
            val invitationQueue=admin.state.value.outbox
            admin.resendGroupInvitation(group,alice.identity.id,emptySet())
            assertEquals(invitationQueue,admin.state.value.outbox)
            admin.resendGroupInvitation(group,alice.identity.id,setOf(invitation.id))
            val resent=admin.state.value.events.last { it.chatId==alice.identity.id && it.isGroupWire("invite") }
            assertNotEquals(invitation.id,resent.id)
            deliver(admin,alice,"invite")
            assertTrue(alice.state.value.groups.single().invited && !alice.state.value.groups.single().closed)
            assertFalse(alice.state.value.groupJoinRequested(alice.state.value.groups.single(),alice.identity.id))
            alice.groupAction(group,"join")
            deliver(alice,admin,"join")
            deliver(admin,alice,"roster")
            assertTrue(alice.identity.id in alice.state.value.groups.single().members)
            bob.removePeer(admin.identity.id,history=false)
            val pendingBeforeLocalExit=bob.state.value.outbox
            bob.groupAction(group,"leave")
            assertTrue(bob.state.value.groups.single().closed)
            assertFalse(bob.identity.id in bob.state.value.groups.single().members)
            assertEquals(pendingBeforeLocalExit,bob.state.value.outbox)
            admin.groupAction(group,"kick",bob.identity.id)
            assertEquals("Пользователь «bob» был удалён из группы.",admin.state.value.groups.single().lines.last().text)
        } finally { root.deleteRecursively() }
    }

    @Test fun lateJoinWallpaperAttachmentsAndRemoval() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(app.cacheDir,"group-test-"+newId()).apply { mkdirs() }
        suspend fun repository(label:String):Repository {
            val dir=File(root,label).apply {mkdirs()}
            return Repository(object:ContextWrapper(app){ override fun getFilesDir()=dir },Identity("submarine-test-group-"+label)).also {it.load()}
        }
        val admin=repository("admin")
        val member=repository("member")
        suspend fun connect(from:Repository,to:Repository) {
            from.addPeer(Invitation(fingerprint=to.identity.id,name="Test",hosts=listOf("127.0.0.1")),"127.0.0.1")
        }
        suspend fun deliver(from:Repository,to:Repository,event:Event) {
            val data=event.attachment?.let {Base64.encodeToString(from.attachmentBytes(from.identity.id,it),Base64.NO_WRAP)}
            to.receive(from.identity.id,Packet(name="Test",status="",event=event,data=data))
        }
        fun packet(from:Repository,op:String)=from.state.value.events.last { it.kind==Kind.GROUP && it.origin==from.identity.id && codec.decodeFromString<GroupWire>(it.text).op==op }
        val image=File(File(app.cacheDir,"exports").apply {mkdirs()},newId()+".png")
        try {
            connect(admin,member); connect(member,admin)
            admin.profile("Test","На связи")
            val sender=admin.identity.id
            assertFalse(admin.state.value.secretAppearance)
            admin.unlockAppearance()
            assertEquals(WordmarkMode.GRADIENT,admin.state.value.wordmarkMode)
            assertNull(admin.state.value.nickTints[sender])
            admin.nickTint(0x497ad0,WordmarkMode.GRADIENT,11)
            val tint=admin.state.value.nickTints.getValue(sender)
            val tintedPacket=Packet(name="Test",status="На связи",data=tint.profileData(null))
            member.receiveNickTint(sender,requireNotNull(parseNickTint(tintedPacket.data)))
            assertEquals(tint,member.state.value.nickTints[sender])
            assertFalse(member.state.value.secretAppearance)
            admin.wordmark(WordmarkMode.GRADIENT,4)
            admin.resetSecretAppearance()
            assertFalse(admin.state.value.secretAppearance)
            assertEquals(WordmarkMode.PLAIN,admin.state.value.wordmarkMode)
            assertEquals(8,admin.state.value.wordmarkSeconds)
            member.receive(sender,tintedPacket.copy(data=admin.state.value.nickTints.getValue(sender).profileData(null)))
            member.receive(sender,tintedPacket)
            assertEquals(-1,member.state.value.nickTints.getValue(sender).rgb)
            val changedAt=admin.state.value.statusActivity.getValue(sender)
            admin.profile("Test","На связи")
            assertEquals(changedAt,admin.state.value.statusActivity.getValue(sender))
            val profile=Packet(name="Test",status="На связи",data=changedAt.toString())
            member.receive(sender,profile)
            member.receive(sender,profile.copy(status="Старый статус",data=(changedAt-IDLE_ACTIVITY_MS).toString()))
            member.receive(sender,profile)
            assertEquals("На связи",member.state.value.peers.single().status)
            assertEquals(changedAt,activityTimes(member.state.value).getValue(sender))
            admin.createGroup("Test",setOf(member.identity.id))
            val id=admin.state.value.groups.single().id
            deliver(admin,member,packet(admin,"invite"))
            val bitmap=Bitmap.createBitmap(32,32,Bitmap.Config.ARGB_8888)
            image.outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}; bitmap.recycle()
            val uri=FileProvider.getUriForFile(app,"${app.packageName}.files",image)
            admin.groupWallpaper(id,uri)
            admin.groupAvatar(id,uri)
            admin.groupAction(id,"status","🌊 На связи")
            member.groupAction(id,"join"); deliver(member,admin,packet(member,"join"))
            deliver(admin,member,packet(admin,"roster"))
            val wallpaper=packet(admin,"wallpaper")
            deliver(admin,member,wallpaper)
            val avatar=packet(admin,"avatar")
            deliver(admin,member,avatar)
            val group=member.state.value.groups.single()
            assertEquals("🌊 На связи",group.status)
            assertArrayEquals(admin.attachmentBytes(admin.identity.id,wallpaper.attachment!!),member.attachmentBytes(admin.identity.id,group.wallpaper!!))
            assertArrayEquals(admin.attachmentBytes(admin.identity.id,avatar.attachment!!),member.attachmentBytes(admin.identity.id,group.avatar!!))
            member.sendGroup(id,"Фото",listOf(member.importFile(uri)))
            val optimistic=member.state.value.groups.single().lines.single()
            assertTrue(optimistic.id in member.state.value.groups.single().pendingLineIds)
            assertArrayEquals(image.readBytes(),member.attachmentBytes(member.identity.id,optimistic.attachment!!))
            deliver(member,admin,packet(member,"say")); deliver(admin,member,packet(admin,"line"))
            assertTrue(member.state.value.groups.single().pendingLineIds.isEmpty())
            assertEquals(optimistic.id,member.state.value.groups.single().lines.single().id)
            val line=member.state.value.groups.single().lines.single()
            admin.send(member.identity.id,"Личный чат")
            val direct=messages(admin.state.value,member.identity.id,admin.identity.id).last()
            deliver(admin,member,direct.base)
            member.pinMessage(admin.identity.id,direct.base.id,true)
            val directPin=packet(member,"directPin")
            deliver(member,admin,directPin)
            assertTrue(admin.state.value.chatPins.getValue(member.identity.id).getValue(direct.base.id).active)
            admin.pinMessage(member.identity.id,direct.base.id,false)
            deliver(admin,member,packet(admin,"directPin"))
            deliver(member,admin,directPin.copy(id=newId()))
            assertFalse(admin.state.value.chatPins.getValue(member.identity.id).getValue(direct.base.id).active)
            assertFalse(member.state.value.chatPins.getValue(admin.identity.id).getValue(direct.base.id).active)
            member.groupAction(id,"pin","true",line.id)
            deliver(member,admin,packet(member,"pin"))
            val pinned=packet(admin,"pinState")
            deliver(admin,member,pinned)
            assertTrue(member.state.value.groups.single().pins.getValue(line.id).active)
            admin.groupAction(id,"pin","false",line.id)
            deliver(admin,member,packet(admin,"pinState"))
            deliver(admin,member,pinned.copy(id=newId()))
            assertFalse(member.state.value.groups.single().pins.getValue(line.id).active)
            admin.groupAction(id,"react","⚓",line.id)
            deliver(admin,member,packet(admin,"mark"))
            for(expected in listOf("⚓",null)) {
                admin.react(direct,"⚓")
                deliver(admin,member,admin.state.value.events.last { it.kind==Kind.REACTION })
                assertEquals(expected,messages(member.state.value,admin.identity.id,member.identity.id).last().reactions[admin.identity.id])
                member.groupAction(id,"react","⚓",line.id)
                assertEquals(expected,member.state.value.groups.single().reactions[line.id]?.get(member.identity.id))
                deliver(member,admin,packet(member,"react"))
                deliver(admin,member,packet(admin,"mark"))
                val reactions=member.state.value.groups.single().reactions[line.id].orEmpty()
                assertEquals(expected,reactions[member.identity.id])
                assertEquals("⚓",reactions[admin.identity.id])
                assertEquals(if(expected==null) 1 else 2,reactions.values.count {it=="⚓"})
            }
            for(selection in listOf("🔥","❤️","🔥")) {
                admin.react(direct,selection)
                deliver(admin,member,admin.state.value.events.last {it.kind==Kind.REACTION})
                member.groupAction(id,"react",selection,line.id)
                deliver(member,admin,packet(member,"react"))
                deliver(admin,member,packet(admin,"mark"))
                val directSelection=messages(member.state.value,admin.identity.id,member.identity.id).last().reactions[admin.identity.id]
                val groupSelection=member.state.value.groups.single().reactions[line.id]?.get(member.identity.id)
                assertEquals(directSelection,groupSelection)
                if(selection=="❤️") assertEquals(setOf("🔥","❤️"),directSelection.reactionSet())
            }
            assertEquals("❤️",member.state.value.groups.single().reactions[line.id]?.get(member.identity.id))
            admin.send(member.identity.id,"Фото для пересылки",attachment=admin.importFile(uri))
            repeat(18) {admin.send(member.identity.id,"Номер "+it)}
            val batch=messages(admin.state.value,member.identity.id,admin.identity.id).takeLast(20)
            admin.forward(batch.reversed(),admin.identity.id)
            val saved=messages(admin.state.value,admin.identity.id,admin.identity.id)
            assertEquals(20,saved.size)
            assertEquals(batch.map {it.text},saved.map {it.text})
            assertTrue(saved.all {it.base.forwarded})
            val copied=saved.single {it.base.attachment!=null}.base.attachment!!
            assertArrayEquals(image.readBytes(),admin.attachmentBytes(admin.identity.id,copied))
            assertTrue(runCatching {admin.forward(batch+batch.first(),admin.identity.id)}.isFailure)
            assertEquals(20,messages(admin.state.value,admin.identity.id,admin.identity.id).size)
            assertEquals(member.identity.id,line.author)
            assertArrayEquals(image.readBytes(),member.attachmentBytes(admin.identity.id,line.attachment!!))
            assertTrue(runCatching {member.groupWallpaper(id,null)}.isFailure)
            admin.groupWallpaper(id,null); deliver(admin,member,packet(admin,"wallpaper"))
            deliver(admin,member,wallpaper.copy(id=newId()))
            assertNull(member.state.value.groups.single().wallpaper)
            member.groupAction(id,"editLine","Новая подпись",line.id)
            deliver(member,admin,packet(member,"editLine"))
            val edit=packet(admin,"editLine")
            deliver(admin,member,edit)
            val edited=member.state.value.groups.single().lines.single()
            assertEquals("Новая подпись",edited.text)
            member.forward(edited.asMessage(group),member.identity.id)
            val forwarded=messages(member.state.value,member.identity.id,member.identity.id).last()
            assertEquals(edited.text,forwarded.text)
            assertArrayEquals(image.readBytes(),member.attachmentBytes(member.identity.id,forwarded.base.attachment!!))
            member.forward(forwarded,id)
            deliver(member,admin,packet(member,"say"))
            deliver(admin,member,packet(admin,"line"))
            assertEquals(1,member.state.value.groups.single().forwardedLines.size)
            member.sendGroup(id,"Ответ",emptyList(),line.id)
            deliver(member,admin,packet(member,"say"))
            deliver(admin,member,packet(admin,"line"))
            val reply=member.state.value.groups.single().lines.last()
            assertEquals(edited.text,member.state.value.groups.single().replies[reply.id]?.excerpt)
            admin.removeGroupLines(id,setOf(reply.id,line.id),everyone=false)
            assertTrue(admin.state.value.groups.single().hiddenLines.containsAll(setOf(reply.id,line.id)))
            assertTrue(member.state.value.groups.single().hiddenLines.isEmpty())
            member.removeGroupLines(id,setOf(line.id))
            assertTrue(line.id in member.state.value.groups.single().hiddenLines)
            deliver(member,admin,packet(member,"removeLine"))
            deliver(admin,member,packet(admin,"removeLine"))
            deliver(admin,member,edit.copy(id=newId()))
            assertFalse(member.state.value.groups.single().lines.any { it.id==line.id })
            val photos=List(3) { member.importFile(uri) }
            member.sendGroup(id,"Три фотографии",photos)
            val pendingAlbum=groupTimelineRows(member.state.value.groups.single().lines).last()
            assertEquals(photos.map { it.id },pendingAlbum.map { it.attachment?.id })
            val outbound=member.state.value.events.filter { it.origin==member.identity.id && it.kind==Kind.GROUP && it.attachment in photos }
            assertEquals(3,outbound.size)
            outbound.reversed().forEach { deliver(member,admin,it) }
            val adminAlbum=groupTimelineRows(admin.state.value.groups.single().lines).last()
            assertEquals(listOf(0,1,2),adminAlbum.map { it.album?.position })
            assertEquals(pendingAlbum.map { it.id },adminAlbum.map { it.id })
            val albumFiles=adminAlbum.map { it.attachment }
            val relayed=admin.state.value.events.filter { it.origin==admin.identity.id && it.kind==Kind.GROUP && it.attachment in albumFiles }
            assertEquals(3,relayed.size)
            assertTrue(relayed.all { codec.decodeFromString<GroupWire>(it.text).line?.album==null })
            relayed.reversed().forEach { deliver(admin,member,it) }
            deliver(admin,member,relayed.first())
            val memberGroup=member.state.value.groups.single()
            val memberAlbum=groupTimelineRows(memberGroup.lines).last()
            assertEquals(pendingAlbum.map { it.id },memberAlbum.map { it.id })
            assertEquals("Три фотографии",memberAlbum.first().text)
            assertTrue(memberGroup.pendingLineIds.isEmpty())
            assertEquals(memberAlbum.map { it.id },albumPhotosForSaving(member.state.value,memberAlbum[1].asMessage(memberGroup),member.identity.id)
                .map { it.base.id })
            repeat(24) { admin.sendGroup(id,"Строка истории $it",emptyList()) }
            val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
            fun awaitNode(match:(android.view.accessibility.AccessibilityNodeInfo)->Boolean):android.view.accessibility.AccessibilityNodeInfo {
                val labels=mutableListOf<String>()
                fun search(node:android.view.accessibility.AccessibilityNodeInfo?):android.view.accessibility.AccessibilityNodeInfo? {
                    if(node==null) return null
                    listOfNotNull(node.text,node.contentDescription).forEach { labels.add(it.toString()) }
                    if(match(node)) return node
                    for(index in 0 until node.childCount) search(node.getChild(index))?.let { return it }
                    return null
                }
                repeat(60) {
                    labels.clear()
                    if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
                    search(automation.rootInActiveWindow)?.let { return it }
                    Thread.sleep(100)
                }
                error("Expected group control was not found. Visible labels: $labels")
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                    val state=admin.state.collectAsState().value
                    GroupPage(admin,state,id,open={},save={},forward={},close={})
                } } }
                awaitNode { it.text?.toString()?.contains("Строка истории 23")==true }
                assertTrue(awaitNode { it.isScrollable }.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
                awaitNode { it.contentDescription?.toString()?.contains("К последним сообщениям")==true }
                member.sendGroup(id,"Новое сообщение для перехода",emptyList())
                deliver(member,admin,packet(member,"say"))
                assertEquals("Новое сообщение для перехода",admin.state.value.groups.single().lines.last().text)
                var jump:android.view.accessibility.AccessibilityNodeInfo?=awaitNode { it.contentDescription?.toString()?.contains("К новым сообщениям · 1")==true }
                while(jump!=null && !jump.isClickable) jump=jump.parent
                assertTrue(jump?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)==true)
                awaitNode { it.text?.toString()?.contains("Новое сообщение для перехода")==true }
            }
            member.groupAction(id,"leave")
            assertTrue(member.state.value.groups.single().closed)
            deliver(member,admin,packet(member,"leave"))
            assertFalse(member.identity.id in admin.state.value.groups.single().members)
        } finally {image.delete();root.deleteRecursively()}
    }
}
