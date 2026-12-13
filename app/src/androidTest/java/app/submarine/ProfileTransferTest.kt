package app.submarine

import android.content.ContextWrapper
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.*
import java.io.File
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProfileTransferTest {
    @Test fun restoredSignerSurvivesClearingImportAndExportBuffers() {
        val alias="profile-signer-${newId()}"
        try {
            val original=Identity(alias)
            val imported=original.transferable()
            val restored=Identity(restored=TransferSigner(imported))
            imported.secret.fill(0)
            repeat(2) {
                val exported=restored.transferable()
                try {
                    val reopened=Identity(restored=TransferSigner(exported))
                    val challenge="profile signature".encodeToByteArray()
                    assertEquals(original.id,reopened.id)
                    assertTrue(verifyAccountSignature(
                        TransferSigner(exported).root.publicKey,challenge,reopened.sign(challenge)))
                } finally {
                    exported.secret.fill(0)
                }
            }
        } finally {
            java.security.KeyStore.getInstance("AndroidKeyStore").apply {load(null);deleteEntry(alias)}
        }
    }

    @Test fun encryptedMovePreservesTrustAndSurvivesRestart() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(app.cacheDir,"profile-test-"+newId()).apply {mkdirs()}
        fun context(name:String)=object:ContextWrapper(app) {override fun getFilesDir()=File(root,name).apply {mkdirs()}}
        val source=Repository(context("source"),Identity("submarine-fixture-original"))
        val target=Repository(context("target"),Identity("submarine-fixture-target"))
        val other=Repository(context("peer"),Identity("submarine-fixture-peer"))
        val archive=File(root,"profile.submarine")
        val uri=Uri.fromFile(archive)
        val password="long fixture passphrase"
        val url="https://disk.yandex.ru/d/submarine-fixture"
        val executor=Executors.newSingleThreadExecutor()
        try {
            for(repo in listOf(source,target,other)) repo.load()
            assertFalse(target.state.value.profileComplete)
            source.finishProfile("Капитан","На связи",null)
            val invitation=other.cloudCrypto.invitation("Контакт",url)
            source.addPeer(invitation,"")
            source.createGroup("Группа капитана",setOf(other.identity.id))
            val originalGroup=source.state.value.groups.single()
            source.configureDisk("app:/submarine-"+newId(),url)
            val original=source.cloudCrypto.invitation("Капитан",url)
            val trusted=Peer(original.fingerprint,original.name,"",signingKey=original.signingKey,encryptionKey=original.encryptionKey)
            val remote=source.state.value.peers.single()
            val message="Сохранённый ключ".toByteArray()
            val pending=other.cloudCrypto.encrypt(trusted,message)
            source.exportProfile(uri,password.toCharArray())
            assertFalse(archive.readBytes().toString(Charsets.UTF_8).contains("Капитан"))
            assertTrue(runCatching {target.importProfile(uri,"wrong password".toCharArray())}.isFailure)
            assertFalse(target.state.value.profileComplete)
            target.importProfile(uri,password.toCharArray())
            val restored=Repository(context("target"),Identity("submarine-fixture-target"))
            restored.load()
            assertTrue(restored.ready.value)
            assertTrue(restored.state.value.profileComplete)
            assertEquals(source.identity.id,restored.identity.id)
            assertEquals(source.state.value.diskPath,restored.state.value.diskPath)
            assertEquals("Капитан",restored.state.value.name)
            assertEquals(remote,restored.state.value.peers.single())
            val restoredGroup=restored.state.value.groups.single()
            assertEquals(originalGroup.id,restoredGroup.id)
            assertEquals(source.identity.id,restoredGroup.admin)
            assertEquals(originalGroup.members,restoredGroup.members)
            assertEquals(originalGroup.pending,restoredGroup.pending)
            assertArrayEquals(message,restored.cloudCrypto.decrypt(remote,pending))
            assertArrayEquals(message,other.cloudCrypto.decrypt(trusted,restored.cloudCrypto.encrypt(remote,message)))
            assertTrue(verifyCloudInvitation(restored.cloudCrypto.invitation("Капитан",url)))
            assertTrue(runCatching {restored.importProfile(uri,password.toCharArray())}.isFailure)
            val cutoff=restored.state.value.diskHistoryCutoff
            assertTrue(cutoff>0)
            assertTrue(restored.state.value.diskHistoryPending.isEmpty())
            restored.selectDiskHistoryContacts(setOf(remote.id))
            val historical=Event(chatId=remote.id,origin=remote.id,text="Из истории",timestamp=cutoff-2000)
            val live=Event(chatId=remote.id,origin=remote.id,text="Новое",timestamp=cutoff+1000)
            restored.receive(remote.id,Packet(name=remote.name,status="",event=historical),historyPublishedAt=cutoff-1000)
            restored.receive(remote.id,Packet(name=remote.name,status="",event=live))
            restored.receive(remote.id,Packet(name=remote.name,status="",event=historical),historyPublishedAt=cutoff-1000)
            val resumed=Repository(context("target"),Identity("submarine-fixture-target"))
            resumed.load()
            assertEquals(setOf(remote.id),resumed.state.value.diskHistoryPending)
            assertEquals(listOf(historical.id,live.id),messages(resumed.state.value,remote.id,resumed.identity.id).map { it.base.id })
            assertEquals(listOf(live.id),unreadMessages(resumed.state.value,remote.id,resumed.identity.id).map { it.base.id })
            resumed.completeDiskHistoryRestore()
            assertTrue(resumed.state.value.diskHistoryPending.isEmpty())
            (other.identity.context {setOf(original.fingerprint)}.serverSocketFactory.createServerSocket(0,1,java.net.InetAddress.getLoopbackAddress()) as SSLServerSocket).use { server ->
                server.needClientAuth=true;server.enabledProtocols=arrayOf("TLSv1.3");server.soTimeout=8000
                val result=executor.submit<String> { (server.accept() as SSLSocket).use { socket ->
                    socket.soTimeout=8000; socket.startHandshake()
                    require(socket.inputStream.read()==42);socket.outputStream.write(7);socket.outputStream.flush()
                    authenticatedIdentity(socket.session.peerCertificates.map {it as X509Certificate})
                } }
                (restored.identity.context {setOf(other.identity.id)}.socketFactory.createSocket(java.net.InetAddress.getLoopbackAddress(),server.localPort) as SSLSocket).use {socket -> socket.soTimeout=8000;socket.enabledProtocols=arrayOf("TLSv1.3");
                    try {socket.startHandshake();socket.outputStream.write(42);socket.outputStream.flush();assertEquals(7,socket.inputStream.read())} catch(e:Exception){result.get(9,TimeUnit.SECONDS);throw e}
                    assertEquals(original.fingerprint,result.get(8,TimeUnit.SECONDS))}
            }
        } finally {executor.shutdownNow();root.deleteRecursively()}
    }
}
