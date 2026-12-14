package app.submarine

import android.content.ContextWrapper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.*
import app.submarine.ui.CallScreen
import app.submarine.ui.VkWebSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CallAuthorizationUiTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()

    @Test fun vkLoginProbesOnceAndReopensTheTurnInvitationAfterVerifiedSignIn():Unit = runBlocking {
        val target=instrumentation.targetContext
        val directory=File(target.cacheDir,"login-probe-"+newId()).apply { mkdirs() }
        lateinit var fixture:SubmarineApp
        val context=object:ContextWrapper(target) {
            override fun getApplicationContext()=fixture
            override fun getFilesDir()=directory
            override fun checkPermission(permission:String,pid:Int,uid:Int)=
                if(permission==android.Manifest.permission.RECORD_AUDIO) android.content.pm.PackageManager.PERMISSION_GRANTED
                else super.checkPermission(permission,pid,uid)
        }
        try {
            fixture=android.app.Instrumentation.newApplication(SubmarineApp::class.java,context) as SubmarineApp
            val repo=fixture.repository
            repo.load()
            val peer="a".repeat(64)
            repo.addPeer(Invitation(fingerprint=peer,name="Test",hosts=listOf("127.0.0.1")),"127.0.0.1")
            val link="https://vk.ru/call/join/test_fixture"
            fixture.vkTurn.configure(true,link)
            repo.defaultVkInviteAcceptance()
            assertTrue(repo.state.value.acceptVkInvites)
            repo.acceptVkInvites(false)
            repo.defaultVkInviteAcceptance()
            assertFalse(repo.state.value.acceptVkInvites)
            val controller=CallController(context,repo,DirectTransport(repo)) { throw VkLoginRequired(VK_MOBILE_LOGIN) }
            instrumentation.runOnMainSync {
                controller.start(peer)
                controller.microphoneGranted()
            }
            val deadline=SystemClock.elapsedRealtime()+5000
            while(controller.state.value?.authorizationAttempt==null && SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(25)
            instrumentation.runOnMainSync {
                try {
                    val automatic=checkNotNull(controller.state.value)
                    val attempt=checkNotNull(automatic.authorizationAttempt)
                    assertTrue(automatic.vkLoginSilently)
                    assertEquals(VK_MOBILE_LOGIN,automatic.verificationPage)
                    assertFalse(controller.completeVkLogin(automatic.id,attempt,false))
                    val fallback=checkNotNull(controller.state.value)
                    assertTrue(fallback.needsVkLogin)
                    assertNull(fallback.authorizationAttempt)
                    controller.openAuthorization(fallback.id,VK_MOBILE_LOGIN)
                    val manual=checkNotNull(controller.state.value)
                    assertFalse(manual.vkLoginSilently)
                    assertFalse(controller.completeVkLogin(manual.id,attempt,true))
                    assertTrue(controller.completeVkLogin(manual.id,checkNotNull(manual.authorizationAttempt),true))
                    val resumed=checkNotNull(controller.state.value)
                    assertEquals(automatic.id,resumed.id)
                    assertEquals(link,resumed.verificationPage)
                    assertFalse(resumed.needsVkLogin)
                    assertNotNull(resumed.authorizationAttempt)
                } finally { controller.end();controller.dismiss() }
            }
        } finally { directory.deleteRecursively() }
    }

    @Test fun expiredPrimarySelectsDistinctReceivedInvitation(): Unit = runBlocking {
        val target = instrumentation.targetContext
        val directory = File(target.cacheDir, "invite-test-${newId()}").apply { mkdirs() }
        lateinit var fixture: SubmarineApp
        val context = object : ContextWrapper(target) {
            override fun getApplicationContext() = fixture
            override fun getFilesDir() = directory
            override fun checkPermission(permission: String, pid: Int, uid: Int) =
                if (permission == android.Manifest.permission.RECORD_AUDIO) android.content.pm.PackageManager.PERMISSION_GRANTED
                else super.checkPermission(permission, pid, uid)
        }
        try {
            fixture = android.app.Instrumentation.newApplication(SubmarineApp::class.java, context) as SubmarineApp
            val peer = "c".repeat(64)
            val primary = "https://vk.ru/call/join/expired_fixture"
            val backup = "https://vk.ru/call/join/contact_fixture"
            val repo = fixture.repository
            repo.load()
            repo.addPeer(Invitation(fingerprint = peer, name = "Test", hosts = listOf("127.0.0.1")), "127.0.0.1")
            repo.acceptVkInvites(true)
            repo.receiveVkInvite(peer, SharedVkInvite(1, backup))
            fixture.vkTurn.configure(true, primary)
            fixture.vkTurn.expired(primary)
            val controller = CallController(context, repo, DirectTransport(repo)) { throw VkLinkExpired() }
            instrumentation.runOnMainSync {
                controller.start(peer)
                controller.microphoneGranted()
            }
            val deadline = SystemClock.elapsedRealtime() + 5000
            while (controller.state.value?.awaitingVk != true && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(25)
            assertEquals(backup, controller.state.value?.verificationPage)
            assertNotNull(controller.state.value?.authorizationAttempt)
        } finally {
            check(directory.canonicalFile.parentFile == target.cacheDir.canonicalFile)
            directory.deleteRecursively()
        }
    }

    private fun findText(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null || node.text?.toString() == text || node.contentDescription?.toString() == text) return node
        for (i in 0 until node.childCount) findText(node.getChild(i), text)?.let { return it }
        return null
    }

    private fun click(text:String) {
        val deadline=SystemClock.elapsedRealtime()+8000
        while(SystemClock.elapsedRealtime()<deadline) {
            val root=instrumentation.uiAutomation.rootInActiveWindow
            var node=findText(root, text)
            while(node!=null) {
                if(node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                node=node.parent
            }
            SystemClock.sleep(80)
        }
        fun visibleLabels(node:AccessibilityNodeInfo?):List<String> = if(node==null) emptyList() else
            listOfNotNull(node.text?.toString()?.take(100),node.contentDescription?.toString()?.take(100))+
                (0 until node.childCount).flatMap { visibleLabels(node.getChild(it)) }
        fail("Кнопка не появилась: $text. Видимые подписи: "+
            visibleLabels(instrumentation.uiAutomation.rootInActiveWindow).distinct().take(20))
    }

    @Test fun openAndCloseVerificationWithoutLeavingOutgoingCall(): Unit = runBlocking {
        val app=instrumentation.targetContext
        val directory=File(app.cacheDir,"auth-ui-${newId()}").apply { mkdirs() }
        var foregroundCallId:String?=null
        val context=object:ContextWrapper(app) {
            // The production service observes the application controller, not this isolated test controller.
            override fun startForegroundService(service: android.content.Intent):android.content.ComponentName? {
                foregroundCallId=service.getStringExtra(CallService.EXTRA_CALL_ID)
                return service.component
            }
            override fun stopService(service: android.content.Intent) = true
            override fun getFilesDir()=directory
            override fun checkPermission(permission:String,pid:Int,uid:Int)=
                if(permission==android.Manifest.permission.RECORD_AUDIO) android.content.pm.PackageManager.PERMISSION_GRANTED
                else super.checkPermission(permission,pid,uid)
        }
        try {
            val repo=Repository(context);repo.load()
            val peer="c".repeat(64)
            val link="https://vk.ru/call/join/test_fixture"
            repo.addPeer(Invitation(fingerprint=peer,name="UI test",hosts=listOf("127.0.0.1")),"127.0.0.1")
            val controller=CallController(context,repo,DirectTransport(repo)) { throw VkVerificationRequired(link) }
            ActivityScenario.launch(MainActivity::class.java).use { screen ->
                screen.onActivity { activity ->
                    controller.start(peer,true)
                    controller.microphoneGranted()
                    activity.setContent {
                        val call=controller.state.collectAsState().value
                        if(call!=null) MaterialTheme { CallScreen(call,null,controller,false,false) {} }
                    }
                }
                val before=controller.state.value!!
                click(app.getString(R.string.ui_open_the_vk_check))
                click(app.getString(R.string.ui_close))
                val deadline=SystemClock.elapsedRealtime()+4000
                while(controller.state.value?.authorizationAttempt!=null && SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(50)
                val after=controller.state.value!!
                assertNull(after.authorizationAttempt)
                assertTrue(after.awaitingVk)
                assertTrue(after.detail.contains("закрыта"))
                assertEquals(before.id,after.id)
                assertEquals(before.peer,after.peer)
                assertEquals(before.videoRequest,after.videoRequest)
                assertEquals(before.startedAt,after.startedAt)
                assertTrue(repo.state.value.callHistory.isEmpty())
                if(InstrumentationRegistry.getArguments().getString("liveVkSignIn")=="true") {
                    try {
                        assertFalse("The isolated WebView must start signed out",VkWebSession.signedIn.value)
                        click(app.getString(R.string.ui_open_the_vk_check))
                        click(app.getString(R.string.ui_vk_sign_in))
                        val activityDeadline=SystemClock.elapsedRealtime()+5_000
                        while(controller.state.value?.needsVkLogin!=true && SystemClock.elapsedRealtime()<activityDeadline) {
                            SystemClock.sleep(50)
                        }
                        val signingIn=checkNotNull(controller.state.value)
                        assertTrue(signingIn.needsVkLogin)
                        assertFalse(signingIn.vkLoginSilently)
                        val signInDeadline=SystemClock.elapsedRealtime()+240_000
                        while(SystemClock.elapsedRealtime()<signInDeadline) {
                            val current=controller.state.value
                            if(VkWebSession.signedIn.value && current?.needsVkLogin==false) break
                            SystemClock.sleep(250)
                        }
                        assertTrue("VK did not confirm the WebView session",VkWebSession.signedIn.value)
                        val resumed=checkNotNull(controller.state.value)
                        assertEquals(before.id,resumed.id)
                        assertFalse("The call still asks for VK sign-in",resumed.needsVkLogin)
                        assertTrue("The call ended during VK sign-in",resumed.phase!=CallPhase.ENDED)
                        assertTrue(repo.state.value.callHistory.isEmpty())
                    } finally {
                        instrumentation.runOnMainSync { controller.end();controller.dismiss() }
                    }
                    return@use
                }
                screen.onActivity {
                    controller.openAuthorization(after.id,link)
                    val attempt=controller.state.value!!.authorizationAttempt!!
                    val now=System.currentTimeMillis()
                    val fixture=TurnConfiguration(listOf(TurnServer(listOf("turn:192.0.2.1:3478"),"fixture","fixture")),now,now+300_000)
                    controller.authorizationSucceeded(after.id,attempt,fixture)
                    try {
                        assertEquals(after.id,controller.state.value!!.id)
                        assertEquals(after.id,foregroundCallId)
                        assertFalse(controller.state.value!!.awaitingVk)
                        assertNull(controller.state.value!!.authorizationAttempt)
                    } finally { controller.end();controller.dismiss() }
                }
            }
        } finally { check(directory.canonicalFile.parentFile==app.cacheDir.canonicalFile); directory.deleteRecursively() }
    }
}
