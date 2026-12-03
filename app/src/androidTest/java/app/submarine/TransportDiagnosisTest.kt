package app.submarine
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.net.*
import app.submarine.data.EncryptedFiles
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Test
class TransportDiagnosisTest {
 @Test fun inspectOwnMailbox() = runBlocking {
  val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SubmarineApp
  app.repository.ready.first { it }
  val repo = app.repository
  val api = DiskApi(YandexAccount(app))
  println("DIAG sync starting")
  withTimeout(120000) { app.disk.syncOnce() }
  println("DIAG sync finished status="+app.disk.status.value)
  println("DIAG outbox="+repo.state.value.outbox.size)
  repo.state.value.peers.filter { it.diskUrl.isNotEmpty() }.forEachIndexed { index,peer ->
   try { repo.cloudCrypto.encrypt(peer,byteArrayOf(1,2,3)); println("DIAG crypto OK") } catch(e: Exception) { println("DIAG crypto ${e.javaClass.simpleName}: ${e.message}") }
   val suffix = "c-"+digest("${repo.identity.id}:${peer.id}".toByteArray()).take(32)
   val start = System.currentTimeMillis()
   try {
    val privateItems = api.api("GET","/resources",mapOf("path" to repo.state.value.diskPath+"/"+suffix,"limit" to "1000")).getJSONObject("_embedded").getJSONArray("items")
    val publicItems = api.publicMetadata(repo.state.value.diskUrl,"/"+suffix).getJSONObject("_embedded").getJSONArray("items")
    val privateNames = (0 until privateItems.length()).map { privateItems.getJSONObject(it).getString("name") }.toSet()
    val publicNames = (0 until publicItems.length()).map { publicItems.getJSONObject(it).getString("name") }.toSet()
    val journal = org.json.JSONObject(EncryptedFiles(app).read("cloud-progress").toString(Charsets.UTF_8))
    val uploaded = journal.getJSONArray("uploaded").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
    repo.state.value.events.filter { it.id in repo.state.value.outbox }.forEach { event ->
      println("DIAG pending kind=${event.kind} uploaded=${event.id in uploaded} present=${event.id+".meta" in privateNames || event.id+".bin" in privateNames}")
    }
    println("DIAG peer=$index private=${privateNames.size} public=${publicNames.size} missingPublic=${(privateNames-publicNames).size} elapsed=${System.currentTimeMillis()-start}")
   } catch(e: Exception) { println("DIAG peer=$index error=${e.javaClass.simpleName} elapsed=${System.currentTimeMillis()-start}") }
  }
 }
}
