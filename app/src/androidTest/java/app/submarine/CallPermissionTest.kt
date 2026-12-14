package app.submarine
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CallPermissionTest {
    @Test fun vkVerificationKeepsSameOutgoingCallUntilUserEndsIt() = runBlocking {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val app=instrumentation.targetContext
        val directory=File(app.cacheDir,"vk-wait-${newId()}").apply { mkdirs() }
        val context=object:ContextWrapper(app) {
            override fun getFilesDir()=directory
            override fun checkPermission(permission:String,pid:Int,uid:Int)=
                if(permission==android.Manifest.permission.RECORD_AUDIO) android.content.pm.PackageManager.PERMISSION_GRANTED
                else super.checkPermission(permission,pid,uid)
        }
        try {
            val repo=Repository(context); repo.load()
            val peer="c".repeat(64)
            repo.addPeer(Invitation(fingerprint=peer,name="VK fixture",hosts=listOf("127.0.0.1")),"127.0.0.1")
            var attempts=0
            instrumentation.runOnMainSync {
                val controller=CallController(context,repo,DirectTransport(repo)) {
                    attempts++
                    if(attempts==1) throw VkSessionMissing(hasCallLink=true)
                    throw VkVerificationRequired("https://vk.ru/")
                }
                controller.start(peer,true)
                val id=controller.state.value!!.id
                controller.microphoneGranted()
                assertTrue(controller.state.value!!.awaitingVk)
                assertNull(controller.state.value!!.verificationPage)
                assertTrue(controller.state.value!!.needsVkSetup)
                assertEquals(context.getString(R.string.vk_join_to_continue),controller.state.value!!.detail)
                assertEquals(CallPhase.PERMISSION,controller.state.value!!.phase)
                controller.microphoneGranted()
                assertEquals(1,attempts)
                controller.resumeAfterVk(id)
                assertEquals(2,attempts)
                assertEquals("https://vk.ru/",controller.state.value!!.verificationPage)
                assertFalse(controller.state.value!!.needsVkSetup)
                assertNull(controller.state.value!!.authorizationAttempt)
                controller.openAuthorization(id,"https://vk.ru/")
                val first=controller.state.value!!.authorizationAttempt!!
                controller.authorizationFailed(id,first,"Ошибка загрузки VK")
                assertNull(controller.state.value!!.authorizationAttempt)
                controller.openAuthorization(id,"https://vk.ru/")
                val second=controller.state.value!!.authorizationAttempt!!
                controller.cancelAuthorization(id,first)
                assertEquals(second,controller.state.value!!.authorizationAttempt)
                controller.authorizationSucceeded(id,second,TurnConfiguration(emptyList(),0,0))
                assertTrue(controller.state.value!!.detail.contains("недействительны"))
                assertEquals(id,controller.state.value!!.id)
                assertTrue(controller.state.value!!.videoRequest)
                assertTrue(repo.state.value.callHistory.isEmpty())
                controller.end()
                controller.resumeAfterVk(id)
                assertEquals(2,attempts)
                assertEquals(CallPhase.ENDED,controller.state.value!!.phase)
                controller.dismiss()
            }
        } finally { check(directory.canonicalFile.parentFile==app.cacheDir.canonicalFile); directory.deleteRecursively() }
    }
    @Test fun callWaitsForPermissionAndCanBeCancelledWithoutAudio() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val directory = File(app.cacheDir,"call-permission-${newId()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getFilesDir() = directory }
        try {
            val repo = Repository(context); repo.load()
            val peer = "c".repeat(64)
            repo.addPeer(Invitation(fingerprint = peer,name = "Permission fixture",hosts = listOf("127.0.0.1")),"127.0.0.1")
            assertTrue(repo.state.value.callsEnabled)
            val transport=DirectTransport(repo)
            val offer=CallSignal(callId=newId(),kind=CallSignalKind.OFFER)
            repo.setCallsEnabled(false)
            assertFalse(Repository(context).also { it.load() }.state.value.callsEnabled)
            lateinit var calls: CallController
            instrumentation.runOnMainSync {
                calls = CallController(context,repo,transport)
                calls.start(peer,true)
                transport.acceptCloudSignal(peer,offer)
                assertNull(calls.state.value)
            }
            repo.setCallsEnabled(true)
            instrumentation.runOnMainSync {
                transport.acceptCloudSignal(peer,offer)
                assertNull("Ignored offer must not ring after re-enabling",calls.state.value)
                transport.acceptCloudSignal(peer,offer.copy(id=newId(),callId=newId()))
                assertEquals(CallPhase.INCOMING,calls.state.value?.phase)
                calls.end(); calls.dismiss()
                calls.start(peer)
                assertEquals(CallPhase.PERMISSION,calls.state.value!!.phase)
                assertEquals(0L,calls.state.value!!.connectedAt)
                calls.microphoneDenied()
                assertEquals(CallPhase.PERMISSION,calls.state.value!!.phase)
                calls.end()
                assertEquals(CallPhase.ENDED,calls.state.value!!.phase)
                calls.microphoneGranted() // Late grant after cancellation must not start audio.
                assertEquals(CallPhase.ENDED,calls.state.value!!.phase)
            }
            delay(3500)
            instrumentation.runOnMainSync {
                assertNull("Ended call closes automatically",calls.state.value)
                calls.start(peer); calls.end()
                calls.start(peer)
            }
            delay(3500)
            instrumentation.runOnMainSync {
                assertEquals("Old timeout must not close a new call",CallPhase.PERMISSION,calls.state.value!!.phase)
                calls.end(); calls.dismiss(); assertNull(calls.state.value)
            }
        } finally { check(directory.canonicalFile.parentFile == app.cacheDir.canonicalFile); directory.deleteRecursively() }
    }
}
