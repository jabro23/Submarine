package app.submarine

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.KeyStore

/** Two isolated identities/mailboxes on the logged-in account; all remote reads are anonymous. */
class CloudDeliveryTest {
    @Test fun encryptedDeliveryAcknowledgementEditAndDelete() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(YandexAccount(app).isSignedIn())
        val roots = (1..2).map { File(app.cacheDir,"delivery-test-${newId()}").apply { mkdirs() } }
        val aliases = (1..2).map { "submarine-delivery-test-${newId()}" }
        val contexts = roots.map { root -> object : ContextWrapper(app) { override fun getFilesDir() = root } }
        val repositories = contexts.mapIndexed { i,ctx -> Repository(ctx,Identity(aliases[i])) }
        val directs = repositories.map { DirectTransport(it) }
        val transports = repositories.mapIndexed { i,repo -> DiskTransport(contexts[i],repo,directs[i]) }
        val api = DiskApi(YandexAccount(app))
        try {
            repositories.forEach { it.load() }
            transports.forEach { it.prepare() }
            println("CLOUD_DELIVERY: mailboxes prepared")
            val a = repositories[0]; val b = repositories[1]
            a.addPeer(a.parseInvitation(b.invitation()),"")
            b.addPeer(b.parseInvitation(a.invitation()),"")
            val incomingCall = CompletableDeferred<CallSignal>()
            directs[1].onCallSignal = { _,signal -> if(signal.kind == CallSignalKind.OFFER) incomingCall.complete(signal) }
            a.send(b.identity.id,"Тест защищённой доставки 🌊")
            b.send(a.identity.id,"Встречное сообщение")
            val original = messages(a.state.value,b.identity.id,a.identity.id).single()
            val started = System.currentTimeMillis()
            val offer = CallSignal(callId = newId(),kind = CallSignalKind.OFFER,body = "isolated signaling fixture")
            transports[0].signal(b.identity.id,offer)
            transports.forEach { it.start() }
            withTimeout(40_000) { assertEquals(offer.id,incomingCall.await().id) }
            println("CLOUD_DELIVERY: priority call received ms=${System.currentTimeMillis()-started}")
            withTimeout(60_000) {
                a.state.first { s -> messages(s,b.identity.id,a.identity.id).any { it.text == "Встречное сообщение" } && messages(s,b.identity.id,a.identity.id).any { it.base.id == original.base.id && it.delivered } }
                b.state.first { s -> messages(s,a.identity.id,b.identity.id).any { it.text == "Тест защищённой доставки 🌊" } }
            }
            println("CLOUD_DELIVERY: bidirectional messages and ACK verified ms=${System.currentTimeMillis()-started}")
            b.read(a.identity.id)
            withTimeout(60_000) { a.state.first { s -> messages(s,b.identity.id,a.identity.id).any { it.base.id == original.base.id && it.read } } }
            a.edit(original,"Исправленный текст")
            withTimeout(60_000) { b.state.first { s -> messages(s,a.identity.id,b.identity.id).any { it.text == "Исправленный текст" } } }
            a.deleteMessages(listOf(original),true)
            withTimeout(60_000) { b.state.first { s -> messages(s,a.identity.id,b.identity.id).any { it.base.id == original.base.id && it.deleted } } }
            println("CLOUD_DELIVERY: read receipt, edit and deletion verified")
        } catch(e: Exception) {
            println("CLOUD_DELIVERY: failure ${e.javaClass.simpleName} statuses=${transports.map { it.status.value }}")
            for(repo in repositories) {
                val peer = repo.state.value.peers.firstOrNull() ?: continue
                val pair = "c-"+digest("${repo.identity.id}:${peer.id}".toByteArray()).take(32)
                val names = api.list(repo.state.value.diskUrl,"/$pair")
                for(name in names) {
                    val privateItems = api.api("GET","/resources",mapOf("path" to repo.state.value.diskPath+"/$pair/$name","limit" to "200")).getJSONObject("_embedded").getJSONArray("items")
                    val pub = api.publicMetadata(repo.state.value.diskUrl,"/$pair/$name").getJSONObject("_embedded").getJSONArray("items")
                    val fresh = api.api("GET","/public/resources",mapOf("public_key" to repo.state.value.diskUrl,"path" to "/$pair/$name","limit" to "200","_ts" to System.nanoTime().toString()),false).getJSONObject("_embedded").getJSONArray("items")
                    fun done(a: org.json.JSONArray) = (0 until a.length()).count { a.getJSONObject(it).getString("name").startsWith("done_") }
                    println("CLOUD_DELIVERY: commit private=${done(privateItems)} public=${done(pub)} fresh=${done(fresh)} items=${privateItems.length()}/${pub.length()}/${fresh.length()}")
                }
            }
            throw e
        } finally {
            transports.forEach { it.stopAndJoin() }
            for(repo in repositories) if(repo.state.value.diskPath.isNotEmpty()) api.remove(repo.state.value.diskPath)
            println("CLOUD_DELIVERY: temporary mailboxes removed")
            roots.forEach { check(it.canonicalFile.parentFile == app.cacheDir.canonicalFile); it.deleteRecursively() }
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }; aliases.forEach { store.deleteEntry(it) }
        }
    }
}
