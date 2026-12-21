package app.submarine

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.DirectTransport
import app.submarine.net.DiskMailbox
import app.submarine.net.DiskTransport
import app.submarine.net.Identity
import app.submarine.net.digest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap

class DiskParallelDeliveryTest {
    @Test fun ordinaryMessagesPassBothWaysWhileAnotherContactIsStalled() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = File(app.cacheDir, "disk-parallel-${newId()}").apply { mkdir() }
        val aliases = List(3) { "disk-parallel-${newId()}" }
        val contexts = aliases.mapIndexed { index, _ ->
            val directory = File(root, index.toString()).apply { mkdir() }
            object : ContextWrapper(app) {
                override fun getFilesDir() = directory
                override fun getDatabasePath(name: String) = File(directory, name)
            }
        }
        val repos = contexts.mapIndexed { index, context -> Repository(context, Identity(aliases[index])) }
        val direct = repos.map { DirectTransport(it) }
        val release = CompletableDeferred<Unit>()
        val sendBlocked = CompletableDeferred<Unit>()
        val receiveBlocked = CompletableDeferred<Unit>()
        var transports = emptyList<DiskTransport>()
        try {
            repos.forEachIndexed { index, repo ->
                repo.load()
                repo.configureDisk("app:/submarine-test-$index", "https://disk.yandex.ru/d/disk-parallel-$index")
                repo.internetMessages(false)
                repo.keepOnline(false)
            }
            val (a, b, c) = repos
            for (peer in listOf(b, c)) {
                a.addPeer(a.parseInvitation(peer.invitation()), "")
                peer.addPeer(peer.parseInvitation(a.invitation()), "")
            }
            val mailbox = MemoryMailbox(repos.associate { it.state.value.diskUrl to it.state.value.diskPath })
            val toB = "${a.state.value.diskPath}/${folder(a, b)}/"
            val fromB = "/${folder(b, a)}"
            val slowMailbox = object : DiskMailbox by mailbox {
                override suspend fun uploadSmall(path: String, bytes: ByteArray) {
                    if (path.startsWith(toB) && !path.substringAfterLast('/').startsWith("00000000-")) {
                        sendBlocked.complete(Unit)
                        release.await()
                    }
                    mailbox.uploadSmall(path, bytes)
                }
                override suspend fun list(publicUrl: String, path: String, onFile: (String, String) -> Unit): List<String> {
                    if (publicUrl == b.state.value.diskUrl && path == fromB) {
                        receiveBlocked.complete(Unit)
                        release.await()
                    }
                    return mailbox.list(publicUrl, path, onFile)
                }
                override suspend fun listRecentMessages(publicUrl: String, path: String, cutoff: Long, onFile: (String, String) -> Unit): List<String> =
                    list(publicUrl, path, onFile)
            }
            transports = repos.mapIndexed { index, repo ->
                DiskTransport(contexts[index], repo, direct[index], if (index == 0) slowMailbox else mailbox)
            }
            a.send(b.identity.id, "message to delayed contact")
            a.send(c.identity.id, "outgoing in parallel")
            b.send(a.identity.id, "message from delayed contact")
            c.send(a.identity.id, "incoming in parallel")
            withTimeout(45_000) {
                transports[1].syncOnce()
                transports[2].syncOnce()
                val aExchange = launch { transports[0].syncOnce() }
                try {
                    sendBlocked.await()
                    receiveBlocked.await()
                    val waiting=messages(a.state.value,b.identity.id,a.identity.id).single { it.text=="message to delayed contact" }
                    assertTrue(waiting.base.id in transports[0].diskInTransit.value)
                    assertFalse(waiting.base.id in transports[0].uploaded.value)
                    a.state.first { state -> messages(state, c.identity.id, a.identity.id).any { it.text == "incoming in parallel" } }
                    val outgoing = messages(a.state.value, c.identity.id, a.identity.id).single { it.text == "outgoing in parallel" }
                    transports[0].uploaded.first { outgoing.base.id in it }
                    transports[2].syncOnce()
                    assertEquals(1, messages(c.state.value, a.identity.id, c.identity.id).count { it.text == "outgoing in parallel" })
                    assertFalse(aExchange.isCompleted)
                    assertFalse(messages(a.state.value, b.identity.id, a.identity.id).any { it.text == "message from delayed contact" })
                } finally {
                    release.complete(Unit)
                }
                aExchange.join()
                assertTrue(transports[0].diskInTransit.value.isEmpty())
                // Receiving the delayed publication, sending its ACK and reading it
                // take separate passes when the author is polled first.
                repeat(3) { transports.forEach { it.syncOnce() } }
                val dialogC = messages(a.state.value, c.identity.id, a.identity.id)
                assertTrue(dialogC.single { it.text == "outgoing in parallel" }.delivered)
                assertEquals(1, dialogC.count { it.text == "incoming in parallel" })
                val dialogB = messages(a.state.value, b.identity.id, a.identity.id)
                assertTrue(dialogB.single { it.text == "message to delayed contact" }.delivered)
                assertEquals(1, dialogB.count { it.text == "message from delayed contact" })

                val offer=CallSignal(callId=newId(),kind=CallSignalKind.OFFER,body="v=0")
                val incoming=CompletableDeferred<CallSignal>()
                val ringing=java.util.concurrent.atomic.AtomicInteger()
                direct[0].onCallSignal={ sender,signal -> if(sender==c.identity.id) {
                    ringing.incrementAndGet()
                    incoming.complete(signal)
                } }
                c.send(a.identity.id,"message while waiting for a call")
                direct[2].disk=transports[2]
                direct[2].internetLink(a.identity.id,false)
                direct[2].signal(a.identity.id,offer)
                withTimeout(5_000) {
                    while(transports[2].queueSnapshot().signals[a.identity.id]!=1) delay(25)
                }
                transports[2].syncOnce()
                transports[0].pollRecentCalls()
                assertEquals(offer,incoming.await())
                direct[0].acceptCloudSignal(c.identity.id,offer)
                assertEquals(1,ringing.get())
                assertFalse(messages(a.state.value,c.identity.id,a.identity.id).any { it.text=="message while waiting for a call" })
                transports[0].syncOnce()
                assertTrue(messages(a.state.value,c.identity.id,a.identity.id).any { it.text=="message while waiting for a call" })

                val oldOffer=CallSignal(callId=newId(),kind=CallSignalKind.OFFER,body="v=0",
                    createdAt=System.currentTimeMillis()-30*60_000L)
                val recipient=c.state.value.peers.single { it.id==a.identity.id }
                val prefix=c.state.value.diskPath+"/"+folder(c,a)
                suspend fun replay(signal:CallSignal) {
                    val packet=codec.encodeToJsonElement(Packet.serializer(),Packet(name=c.state.value.name,status="",call=signal))
                    val payload=buildJsonObject { put("packet",packet) }
                    val compressed=java.io.ByteArrayOutputStream().also { bytes ->
                        java.util.zip.DeflaterOutputStream(bytes).use { it.write(payload.toString().encodeToByteArray()) }
                    }.toByteArray()
                    mailbox.upload(prefix+"/call-0-"+signal.id+".bin",c.cloudCrypto.encrypt(recipient,compressed))
                    transports[0].syncOnce()
                }
                var expiredSignalRang=false
                direct[0].onCallSignal={ _,_ -> expiredSignalRang=true }
                replay(oldOffer)
                replay(oldOffer.copy(id=newId()))
                assertFalse("An expired offer must never ring",expiredSignalRang)
                val missed=a.state.value.callHistory.single { it.id==oldOffer.callId }
                assertEquals(oldOffer.createdAt,missed.timestamp)
                assertEquals(MISSED_CALL,missed.result)

                val directions=listOf(a to b,b to a,c to a)
                val prefixes=directions.map { (sender,recipient) -> "${sender.state.value.diskPath}/${folder(sender,recipient)}/" }
                val before=prefixes.map(mailbox::textPaths)
                coroutineScope {
                    for((sender,recipient) in directions) launch {
                        repeat(100) { index -> sender.send(recipient.identity.id,"Batch test $index") }
                    }
                }
                repeat(10) {
                    transports[0].syncOnce()
                    transports[1].syncOnce()
                    transports[2].syncOnce()
                }
                for((index,direction) in directions.withIndex()) {
                    val (sender,recipient)=direction
                    val sent=messages(sender.state.value,recipient.identity.id,sender.identity.id)
                        .filter { it.base.origin==sender.identity.id && it.text.startsWith("Batch test ") }
                    val received=messages(recipient.state.value,sender.identity.id,recipient.identity.id)
                        .filter { it.base.origin==sender.identity.id && it.text.startsWith("Batch test ") }
                    assertEquals(100,sent.size)
                    assertTrue(sent.all { it.delivered })
                    assertEquals(sent.map { it.base.id }.toSet(),received.map { it.base.id }.toSet())
                    val published=(mailbox.textPaths(prefixes[index])-before[index]).size
                    android.util.Log.i("SubmarineBatchTest","Direction ${index+1}: 100 texts, $published publications")
                    assertTrue("A hundred texts must fit within twelve publications",published<=12)
                }
            }
        } finally {
            release.complete(Unit)
            transports.forEach { it.stopAndJoin() }
            root.deleteRecursively()
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            aliases.forEach { store.deleteEntry(it) }
        }
    }

    @Test fun lostSinglePublicationAndLostAckRecoverAcrossRestart() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(app.cacheDir,"disk-retry-${newId()}").apply { mkdir() }
        val aliases=List(2) { "disk-retry-${newId()}" }
        val contexts=aliases.mapIndexed { index,_ ->
            val directory=File(root,index.toString()).apply { mkdir() }
            object:ContextWrapper(app) {
                override fun getFilesDir()=directory
                override fun getDatabasePath(name:String)=File(directory,name)
            }
        }
        val now=java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())
        val transports=mutableListOf<DiskTransport>()
        try {
            suspend fun load(index:Int)=Repository(contexts[index],Identity(aliases[index])).also { it.load() }
            var a=load(0)
            var b=load(1)
            listOf(a,b).forEachIndexed { index,repo ->
                repo.configureDisk("app:/submarine-retry-$index","https://disk.yandex.ru/d/disk-retry-$index")
                repo.internetMessages(false)
                repo.keepOnline(false)
            }
            a.addPeer(a.parseInvitation(b.invitation()),"")
            b.addPeer(b.parseInvitation(a.invitation()),"")
            val mailbox=MemoryMailbox(listOf(a,b).associate { it.state.value.diskUrl to it.state.value.diskPath })
            fun transport(index:Int,repo:Repository)=
                DiskTransport(contexts[index],repo,DirectTransport(repo),mailbox,now::get).also { transports+=it }
            var sender=transport(0,a)
            var receiver=transport(1,b)
            val sendPrefix="${a.state.value.diskPath}/${folder(a,b)}/"
            val receivePrefix="${b.state.value.diskPath}/${folder(b,a)}/"
            a.send(b.identity.id,"Retry fixture")
            val eventId=a.state.value.outbox.single()
            sender.syncOnce()
            assertTrue(eventId in sender.uploaded.value)
            assertEquals(MessageRoute.DISK,a.state.value.messageRoutes[eventId])
            assertTrue(eventId !in a.state.value.delivered)
            assertTrue(mailbox.drop("$sendPrefix$eventId.bin"))
            receiver.syncOnce()
            assertTrue(b.state.value.events.none { it.id==eventId })
            now.addAndGet(160_000L)
            sender.syncOnce()
            receiver.syncOnce()
            receiver.syncOnce()
            assertEquals(1,b.state.value.events.count { it.id==eventId })
            val firstAck=mailbox.ackPaths(receivePrefix).single()
            assertTrue(mailbox.drop(firstAck))
            sender.stopAndJoin()
            receiver.stopAndJoin()
            a=load(0)
            b=load(1)
            sender=transport(0,a)
            receiver=transport(1,b)
            now.addAndGet(300_000L)
            sender.syncOnce()
            receiver.syncOnce()
            receiver.syncOnce()
            sender.syncOnce()
            assertTrue(mailbox.ackPaths(receivePrefix).single()!=firstAck)
            assertEquals(1,b.state.value.events.count { it.id==eventId })
            assertTrue(eventId !in a.state.value.outbox)
            a.acknowledge(a.state.value.events.first { it.id==eventId },MessageRoute.YGGDRASIL)
            assertEquals(MessageRoute.DISK,a.state.value.messageRoutes[eventId])
        } finally {
            transports.forEach { it.stopAndJoin() }
            root.deleteRecursively()
            val keys=KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            aliases.forEach(keys::deleteEntry)
        }
        Unit
    }

    private fun folder(sender: Repository, recipient: Repository): String =
        "c-" + digest("${sender.identity.id}:${recipient.identity.id}".toByteArray()).take(32)

    internal class MemoryMailbox(private val roots: Map<String, String>) : DiskMailbox {
        private val files = ConcurrentHashMap<String, ByteArray>()
        fun drop(path:String):Boolean = files.remove(path)!=null
        fun ackPaths(prefix:String):Set<String> = files.keys.filter {
            it.startsWith(prefix) && it.substringAfterLast('/').startsWith("ack-")
        }.toSet()
        fun textPaths(prefix:String):Set<String> = files.keys.filter { path ->
            val name=path.substringAfterLast('/')
            path.startsWith(prefix) && !name.startsWith("00000000-") &&
                !name.startsWith("ack-") && !name.startsWith("capabilities-")
        }.toSet()

        override suspend fun mkdir(path: String) = Unit
        override suspend fun uploadSmall(path: String, bytes: ByteArray) = upload(path, bytes)
        override suspend fun upload(path: String, bytes: ByteArray) {
            files[path] = bytes
        }
        override suspend fun list(publicUrl: String, path: String, onFile: (String, String) -> Unit): List<String> {
            val prefix = roots.getValue(publicUrl) + path + "/"
            return files.keys.filter { it.startsWith(prefix) }.map { key ->
                key.removePrefix(prefix).also { onFile(it, "") }
            }
        }
        override suspend fun download(publicUrl: String, path: String, maxBytes: Int): ByteArray =
            files.getValue(roots.getValue(publicUrl) + path)
    }
}
