package app.submarine

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.messages
import app.submarine.core.peerMacroStatus
import app.submarine.data.Repository
import app.submarine.net.DirectTransport
import app.submarine.net.DiskApi
import app.submarine.net.Identity
import app.submarine.net.YandexAccount
import java.io.File
import java.security.KeyStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class DirectDeviceTest {
    @Test fun exchangeWithoutDisk()=runBlocking {
        val registry=InstrumentationRegistry.getInstrumentation()
        val args=InstrumentationRegistry.getArguments()
        val phase=args.getString("direct_phase")
        assumeTrue(phase=="invite" || phase=="exchange")
        val target=registry.targetContext
        val root=File(target.cacheDir,"direct-device-test")
        val alias="submarine-direct-device-test"
        check(root.canonicalFile.parentFile==target.cacheDir.canonicalFile)
        if(phase=="invite") root.deleteRecursively()
        root.mkdirs()
        val context=object:ContextWrapper(target) { override fun getFilesDir()=root }
        val repo=Repository(context,Identity(alias))
        repo.load()
        repo.profile("Direct device test","")
        if(phase=="invite") {
            registry.sendStatus(0,android.os.Bundle().apply { putString("direct_invite",repo.invitation()) })
            return@runBlocking
        }
        val invite=repo.parseInvitation(requireNotNull(args.getString("direct_peer")))
        val localTag=requireNotNull(args.getString("direct_local_tag"))
        val remoteTag=requireNotNull(args.getString("direct_remote_tag"))
        val port=47474
        val direct=DirectTransport(repo,listenPort=port)
        try {
            assertTrue(repo.state.value.diskUrl.isEmpty())
            assertTrue(invite.diskUrl.isEmpty())
            repo.addPeer(invite.copy(port=port),requireNotNull(args.getString("direct_ip")))
            val macroFile=File(root,"device-test-macro.json")
            macroFile.writeText("""{"name":"Device test","variable":"reading","source":{"file":"device-test.json","field":"reading"}}""")
            repo.importChatMacro(android.net.Uri.fromFile(macroFile))
            repo.enableChatMacro(repo.state.value.chatMacros.single().key,true)
            repo.updateMacroFile("device-test.json",setOf("reading"),mapOf("reading" to "42"),System.currentTimeMillis())
            repo.profile("Direct device test","Value {{reading}}")
            repo.send(invite.fingerprint,"Direct device test $localTag {{reading}}")
            repo.updateMacroFile("device-test.json",setOf("reading"),mapOf("reading" to "43"),System.currentTimeMillis())
            direct.start()
            val result=withTimeoutOrNull(45_000) {
                repo.state.first { state ->
                    val rows=messages(state,invite.fingerprint,repo.identity.id)
                    val peer=state.peers.first { it.id==invite.fingerprint }
                    rows.any { it.text=="Direct device test $remoteTag 42" } &&
                        rows.any { it.text=="Direct device test $localTag 42" && it.delivered } &&
                        state.peerMacroStatus(peer).text=="Value 43"
                }
            }
            val snapshot=repo.state.value
            val rows=messages(snapshot,invite.fingerprint,repo.identity.id)
            assertNotNull("Listener=${direct.listener.value}, link=${direct.links.value[invite.fingerprint]}, " +
                "rows=${rows.size}, delivered=${rows.count { it.delivered }}, publication=${snapshot.macroProfiles.containsKey(invite.fingerprint)}",
                result)
            delay(1500)
        } finally {
            direct.stop()
            check(root.canonicalFile.parentFile==target.cacheDir.canonicalFile)
            root.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }

    @Test fun readDiskQuotaWithExistingAuthorization()=runBlocking {
        val registry=InstrumentationRegistry.getInstrumentation()
        val account=YandexAccount(registry.targetContext)
        val signedIn=account.isSignedIn()
        registry.sendStatus(0,android.os.Bundle().apply { putBoolean("disk_signed_in",signedIn) })
        assumeTrue(signedIn)
        val quota=DiskApi(account).quota()
        assertTrue(quota.total>0 && quota.used>=0)
    }

    @Test fun readAppDiskUsageWithExistingAuthorization()=runBlocking {
        val registry=InstrumentationRegistry.getInstrumentation()
        val account=YandexAccount(registry.targetContext)
        val signedIn=account.isSignedIn()
        registry.sendStatus(0,android.os.Bundle().apply { putBoolean("disk_signed_in",signedIn) })
        assumeTrue(signedIn)
        assertTrue(DiskApi(account).appUsage().bytes>=0)
    }
}
