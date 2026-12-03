package app.submarine
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import java.io.File
class CallHistoryPersistenceTest {
 @Test fun cancelledOutgoingAndDeclinedIncomingSurviveReloadAndClear() = runBlocking {
  val ins = InstrumentationRegistry.getInstrumentation(); val app = ins.targetContext
  val root = File(app.cacheDir,"call-log-${newId()}").apply { mkdirs() }
  val ctx = object: ContextWrapper(app) { override fun getFilesDir() = root }
  try {
   val repo = Repository(ctx); repo.load(); val peer = "e".repeat(64)
   repo.addPeer(Invitation(fingerprint = peer,name = "Call fixture",hosts = listOf("127.0.0.1")),"127.0.0.1")
   val transport = DirectTransport(repo); lateinit var calls: CallController
   val started = System.currentTimeMillis()
   ins.runOnMainSync { calls = CallController(ctx,repo,transport); calls.start(peer); calls.end(); calls.dismiss() }
   withTimeout(5000) { repo.state.first { it.callHistory.size == 1 } }
   val outgoing = repo.state.value.callHistory.single()
   assertFalse(outgoing.incoming); assertFalse(outgoing.connected)
   assertTrue(outgoing.timestamp >= started); assertEquals("Исходящий вызов отменён",outgoing.result)
   val incoming = CallSignal(callId = newId(),kind = CallSignalKind.OFFER,body = "isolated fixture",createdAt = System.currentTimeMillis()-1000)
   transport.acceptCloudSignal(peer,incoming)
   withTimeout(5000) { calls.state.first { it?.phase == CallPhase.INCOMING } }
   ins.runOnMainSync { calls.end(); calls.dismiss() }
   withTimeout(5000) { repo.state.first { it.callHistory.size == 2 } }
   val late = CallSignal(callId = newId(),kind = CallSignalKind.OFFER,body = "late isolated offer")
   transport.acceptCloudSignal(peer,late.copy(id = newId(),kind = CallSignalKind.END,body = ""))
   transport.acceptCloudSignal(peer,late)
   withTimeout(5000) { repo.state.first { it.callHistory.size == 3 } }
   assertEquals("Пропущенный входящий вызов",repo.state.value.callHistory.single { it.id == late.callId }.result)
   val restored = Repository(ctx); restored.load()
   val log = restored.state.value.callHistory.single { it.id == incoming.callId }
   assertEquals(incoming.createdAt,log.timestamp); assertEquals("Входящий вызов отклонён",log.result)
   restored.recordCall(log.copy(result = "updated")); assertEquals(3,restored.state.value.callHistory.size)
   restored.clearHistory(peer); assertTrue(restored.state.value.callHistory.isEmpty())
  } finally { check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile); root.deleteRecursively() }
 }
}
