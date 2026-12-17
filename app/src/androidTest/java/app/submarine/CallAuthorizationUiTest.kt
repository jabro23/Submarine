package app.submarine

import android.content.ContextWrapper
import android.media.AudioManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.*
import app.submarine.ui.CallScreen
import app.submarine.ui.LocalBlurRadius
import app.submarine.ui.SubmarineTheme
import app.submarine.ui.VkWebSession
import app.submarine.ui.vpnClients
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class CallAuthorizationUiTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()

    @Test fun vkLoginProbesOnceAndReopensTheTurnInvitationAfterVerifiedSignIn() = verifyVkLogin(hasSession=false)

    @Test fun activeVkSessionTriesTheCallPageBeforeRequestingLogin() = verifyVkLogin(hasSession=true)

    private fun verifyVkLogin(hasSession:Boolean):Unit = runBlocking {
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
            val controller=CallController(context,repo,DirectTransport(repo),hasVkSession={ hasSession }) { throw VkLoginRequired(VK_MOBILE_LOGIN) }
            instrumentation.runOnMainSync {
                controller.start(peer)
                controller.microphoneGranted()
            }
            val deadline=SystemClock.elapsedRealtime()+5000
            while(controller.state.value?.authorizationAttempt==null && SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(25)
            instrumentation.runOnMainSync {
                try {
                    val first=checkNotNull(controller.state.value)
                    if(hasSession) {
                        assertEquals(link,first.verificationPage)
                        assertFalse(first.needsVkLogin)
                        assertFalse(first.vkLoginSilently)
                        controller.authorizationNeedsVkLogin(first.id,checkNotNull(first.authorizationAttempt),VK_MOBILE_LOGIN)
                    }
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

    @Test fun incomingCallShowsConnectionProgressBeforeAnswering() {
        verifySetupActions(incoming=true)
    }

    @Test fun outgoingCallShowsCancelWhileWaitingForVk() {
        verifySetupActions(incoming=false)
    }

    @Test fun callActionsTransitionFromAnswerToCancelToClose() {
        val context=instrumentation.targetContext
        val app=context.applicationContext as SubmarineApp
        val peer=Peer("c".repeat(64),"Call actions UI test","")
        val call=androidx.compose.runtime.mutableStateOf(CallState(newId(),peer.id,CallPhase.INCOMING,incoming=true))
        fun awaitActions(shown:List<Int>,hidden:List<Int> = emptyList()) {
            val deadline=SystemClock.elapsedRealtime()+5_000
            fun matches():Boolean {
                if(android.os.Build.VERSION.SDK_INT>=33) instrumentation.uiAutomation.clearCache()
                val root=instrumentation.uiAutomation.rootInActiveWindow
                fun labelIsVisible(node:AccessibilityNodeInfo?, text:String):Boolean =
                    node!=null && (node.isVisibleToUser && node.text?.toString()==text ||
                        (0 until node.childCount).any { labelIsVisible(node.getChild(it),text) })
                fun visible(label:Int)=labelIsVisible(root,context.getString(label))
                return shown.all(::visible) && hidden.none(::visible)
            }
            while(!matches() && SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(80)
            assertTrue("The visible call actions should match the call phase",matches())
        }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            if(InstrumentationRegistry.getArguments().getString("landscapePreview")=="true") {
                screen.onActivity { it.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                val deadline=SystemClock.elapsedRealtime()+5_000
                while(context.resources.configuration.orientation!=android.content.res.Configuration.ORIENTATION_LANDSCAPE &&
                    SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(80)
                assertEquals(android.content.res.Configuration.ORIENTATION_LANDSCAPE,context.resources.configuration.orientation)
            }
            screen.onActivity { activity ->
                activity.setContent {
                    MaterialTheme {
                        CallScreen(call.value,peer,app.calls,false,false) { Avatar(peer.displayName) }
                    }
                }
            }
            awaitActions(listOf(R.string.ui_answer_2,R.string.ui_reject))
            screen.onActivity { call.value=call.value.copy(phase=CallPhase.CONNECTING) }
            awaitActions(listOf(R.string.ui_cancellation),listOf(R.string.ui_answer_2,R.string.ui_reject))
            screen.onActivity { call.value=call.value.copy(phase=CallPhase.ENDED) }
            awaitActions(listOf(R.string.ui_close),listOf(R.string.ui_cancellation))
        }
    }

    @Test fun temporaryAudioFocusLossKeepsTheCallAndRestoresAudio() {
        val context=instrumentation.targetContext
        val app=context.applicationContext as SubmarineApp
        val controller=CallController(context,app.repository,app.transport)
        val active=CallState(newId(),"a".repeat(64),CallPhase.ACTIVE,muted=true)
        val callField=CallController::class.java.getDeclaredField("mutable").apply { isAccessible=true }
        val routeField=CallController::class.java.getDeclaredField("audioConfigured").apply { isAccessible=true }
        val pausedField=CallController::class.java.getDeclaredField("audioPausedForFocus").apply { isAccessible=true }
        @Suppress("UNCHECKED_CAST")
        val callState=callField.get(controller) as kotlinx.coroutines.flow.MutableStateFlow<CallState?>
        instrumentation.runOnMainSync {
            callState.value=active
            routeField.setBoolean(controller,true)
            try {
                for(loss in listOf(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)) {
                    controller.onCallAudioFocusChanged(active.id,loss)
                    assertEquals(active,controller.state.value)
                    assertTrue(pausedField.getBoolean(controller))
                    controller.onCallAudioFocusChanged(active.id,AudioManager.AUDIOFOCUS_GAIN)
                    assertFalse(pausedField.getBoolean(controller))
                    assertEquals(active,controller.state.value)
                }
            } finally {
                routeField.setBoolean(controller,false)
                callState.value=null
            }
        }
    }

    @Test fun videoCallShowsPeerNameAndDragsPingBadge() {
        val context=instrumentation.targetContext
        val arguments=InstrumentationRegistry.getArguments()
        val landscape=arguments.getString("landscapePreview")=="true"
        val activateThroughAccessibility=arguments.getString("videoAccessibilityClick")=="true"
        val app=context.applicationContext as SubmarineApp
        val peer=Peer("b".repeat(64),"Video peer UI test", "")
        val controller=CallController(context,app.repository,app.transport)
        org.webrtc.PeerConnectionFactory.initialize(
            org.webrtc.PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        val factory=org.webrtc.PeerConnectionFactory.builder().createPeerConnectionFactory()
        val egl=org.webrtc.EglBase.create()
        val video=CallVideo(context,egl,factory)
        val mediaField=CallController::class.java.getDeclaredField("video").apply { isAccessible=true }
        mediaField.set(controller,video)
        val call=androidx.compose.runtime.mutableStateOf(
            CallState(newId(),peer.id,CallPhase.ACTIVE,remoteVideo=true,videoAvailable=true,rttMs=132))
        fun verifyName(visible:Boolean) {
            val deadline=SystemClock.elapsedRealtime()+5_000
            fun isNameVisible():Boolean {
                if(android.os.Build.VERSION.SDK_INT>=33) instrumentation.uiAutomation.clearCache()
                return findText(instrumentation.uiAutomation.rootInActiveWindow,peer.displayName)?.isVisibleToUser==true
            }
            while(isNameVisible()!=visible && SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(80)
            val actual=isNameVisible()
            if(actual!=visible) {
                instrumentation.uiAutomation.takeScreenshot()?.let { screenshot ->
                    File(context.cacheDir,"call-video-controls-failure.png").outputStream().use {
                        screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
                    }
                }
            }
            assertEquals("Visible peer name should follow call controls",visible,actual)
        }
        fun tapVideo() {
            instrumentation.waitForIdleSync()
            SystemClock.sleep(400)
            val label=context.getString(R.string.call_video_controls)
            val area=checkNotNull(findText(instrumentation.uiAutomation.rootInActiveWindow,label))
            if(activateThroughAccessibility) {
                assertTrue("The video surface should be accessible",area.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                return
            }
            val bounds=android.graphics.Rect().also(area::getBoundsInScreen)
            assertFalse("The video surface should be visible",bounds.isEmpty)
            val downTime=SystemClock.uptimeMillis()
            for(action in listOf(android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_UP)) {
                val touch=android.view.MotionEvent.obtain(downTime,SystemClock.uptimeMillis(),action,
                    bounds.exactCenterX(),bounds.exactCenterY(),0)
                try {
                    touch.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
                    assertTrue("The phone should receive a touch inside the video",instrumentation.uiAutomation.injectInputEvent(touch,true))
                } finally { touch.recycle() }
            }
        }
        fun verifyVerticalPingDrag() {
            val automation=instrumentation.uiAutomation
            fun pingBadge():AccessibilityNodeInfo? {
                if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
                return findText(automation.rootInActiveWindow,"132 мс")
            }
            val deadline=SystemClock.elapsedRealtime()+5_000
            while(pingBadge()==null && SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(80)
            SystemClock.sleep(300)
            val button=checkNotNull(pingBadge())
            assertNull("Video calls should leave the ping badge without a minimize button",
                findText(automation.rootInActiveWindow,context.getString(R.string.call_floating_minimize)))
            val start=android.graphics.Rect().also(button::getBoundsInScreen)
            val distance=context.resources.displayMetrics.density*112
            val downTime=SystemClock.uptimeMillis()
            fun touch(action:Int,progress:Float) {
                val event=android.view.MotionEvent.obtain(downTime,SystemClock.uptimeMillis(),action,
                    start.exactCenterX(),start.exactCenterY()+distance*progress,0)
                try {
                    event.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
                    assertTrue(automation.injectInputEvent(event,true))
                } finally { event.recycle() }
            }
            touch(android.view.MotionEvent.ACTION_DOWN,0f)
            for(step in 1..16) {
                SystemClock.sleep(18)
                touch(android.view.MotionEvent.ACTION_MOVE,step/16f)
            }
            touch(android.view.MotionEvent.ACTION_UP,1f)
            instrumentation.waitForIdleSync()
            val end=android.graphics.Rect().also(checkNotNull(pingBadge())::getBoundsInScreen)
            assertTrue("The badge should follow the vertical drag",end.centerY()>start.centerY()+distance/2)
            assertTrue("The ping badge must stay in the same column during vertical movement",
                kotlin.math.abs(end.centerX()-start.centerX())<=2)
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { screen ->
                val orientation=if(landscape) android.content.res.Configuration.ORIENTATION_LANDSCAPE
                    else android.content.res.Configuration.ORIENTATION_PORTRAIT
                screen.onActivity { activity ->
                    activity.requestedOrientation=if(landscape) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                val rotationDeadline=SystemClock.elapsedRealtime()+5_000
                while(context.resources.configuration.orientation!=orientation &&
                    SystemClock.elapsedRealtime()<rotationDeadline) SystemClock.sleep(80)
                assertEquals(orientation,context.resources.configuration.orientation)
                screen.onActivity { activity ->
                    activity.setContent {
                        MaterialTheme {
                            CallScreen(call.value,peer,controller,false,true,onMinimize={}) {
                                Box(Modifier.size(96.dp).semantics { contentDescription="Test call avatar" })
                            }
                        }
                    }
                }
                verifyName(true)
                verifyVerticalPingDrag()
                tapVideo()
                verifyName(false)
                screen.onActivity { call.value=call.value.copy(localVideo=true) }
                tapVideo()
                verifyName(true)
                screen.onActivity { call.value=call.value.copy(remoteVideo=false) }
                verifyName(true)
                fun nameIsDirectlyBelowAvatar():Boolean {
                    if(android.os.Build.VERSION.SDK_INT>=33) instrumentation.uiAutomation.clearCache()
                    val root=instrumentation.uiAutomation.rootInActiveWindow
                    val avatar=findText(root,"Test call avatar") ?: return false
                    val name=findText(root,peer.displayName) ?: return false
                    val avatarBounds=android.graphics.Rect().also(avatar::getBoundsInScreen)
                    val nameBounds=android.graphics.Rect().also(name::getBoundsInScreen)
                    val gapDp=(nameBounds.top-avatarBounds.bottom)/context.resources.displayMetrics.density
                    return gapDp in 0f..18f && kotlin.math.abs(avatarBounds.centerX()-nameBounds.centerX())<=2
                }
                val deadline=SystemClock.elapsedRealtime()+5_000
                while(!nameIsDirectlyBelowAvatar() && SystemClock.elapsedRealtime()<deadline) SystemClock.sleep(80)
                assertTrue("The name should sit directly below the remote avatar",nameIsDirectlyBelowAvatar())
                tapVideo()
                verifyName(true)
                assertTrue("Hiding the call controls should leave the name with the avatar",nameIsDirectlyBelowAvatar())
            }
        } finally {
            mediaField.set(controller,null)
            video.release()
            egl.release()
            factory.dispose()
        }
    }

    private fun verifySetupActions(incoming: Boolean) {
        val context=instrumentation.targetContext
        val app=context.applicationContext as SubmarineApp
        val arguments=InstrumentationRegistry.getArguments()
        val landscape=arguments.getString("landscapePreview")=="true"
        val tallLandscape=landscape && arguments.getString("tallLandscape")=="true"
        val peer=Peer("a".repeat(64),"Алекс","")
        val call=if(incoming) CallState(newId(),peer.id,CallPhase.INCOMING,incoming=true)
            else CallState(newId(),peer.id,CallPhase.OUTGOING,detail="Ожидаем вход в VK",awaitingVk=true,needsVkLogin=true)
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            if(landscape) {
                screen.onActivity { it.requestedOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                val rotationDeadline=SystemClock.elapsedRealtime()+5_000
                while(context.resources.configuration.orientation!=android.content.res.Configuration.ORIENTATION_LANDSCAPE &&
                    SystemClock.elapsedRealtime()<rotationDeadline) SystemClock.sleep(80)
                assertEquals(android.content.res.Configuration.ORIENTATION_LANDSCAPE,context.resources.configuration.orientation)
            }
            screen.onActivity { activity ->
                activity.setContent {
                    val density=LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides if(tallLandscape)
                        Density(density.density * .70f,1.3f) else density, LocalBlurRadius provides 12f) {
                        val preview: @androidx.compose.runtime.Composable () -> Unit = {
                            CallScreen(call,peer,app.calls,false,false) {
                                Avatar(peer.displayName,size=84.dp)
                            }
                        }
                        val pickerTheme = arguments.getString("vpnPickerTheme")
                        if(pickerTheme==null) MaterialTheme(content=preview)
                        else SubmarineTheme(dark=pickerTheme=="dark",content=preview)
                    }
                }
            }
            val connecting=context.getString(R.string.call_establishing_connection)
            val answer=context.getString(R.string.ui_answer_2)
            val decline=context.getString(R.string.ui_reject)
            val cancel=context.getString(R.string.ui_cancellation)
            val actions=if(incoming) listOf(answer,decline) else listOf(cancel)
            val initialLabels=actions+if(incoming) connecting else call.detail
            val deadline=SystemClock.elapsedRealtime()+5_000
            var ready=false
            while(SystemClock.elapsedRealtime()<deadline) {
                val root=instrumentation.uiAutomation.rootInActiveWindow
                if(initialLabels.all { findText(root,it)?.isVisibleToUser==true }) {
                    ready=true
                    break
                }
                SystemClock.sleep(80)
            }
            assertTrue("Call progress and actions should be visible",ready)
            if(arguments.getString("activeVpn")=="true") {
                val manager=context.getSystemService(android.net.ConnectivityManager::class.java)
                @Suppress("DEPRECATION")
                val visibleVpn=manager.allNetworks.any { network -> manager.getNetworkCapabilities(network)
                    ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)==true }
                assertTrue("The VPN must be visible to the test app",visibleVpn)
                val title=context.getString(R.string.call_vpn_title)
                val clients=vpnClients(context.packageManager)
                val clientPackage=arguments.getString("openVpnClient")
                val clientToOpen=clients.firstOrNull { it.packageName==clientPackage }
                if(clientPackage!=null) assertNotNull("The installed VPN client should be discoverable",clientToOpen)
                val vpnAction=when {
                    clients.isEmpty() -> context.getString(R.string.call_vpn_settings)
                    else -> context.getString(R.string.call_vpn_open_app)
                }
                fun saveScreenshot(name:String) {
                    val screenshot=checkNotNull(instrumentation.uiAutomation.takeScreenshot())
                    File(context.cacheDir,name).outputStream().use {
                        assertTrue(screenshot.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it))
                    }
                }
                if(landscape) {
                    val noticeDeadline=SystemClock.elapsedRealtime()+5_000
                    while(findText(instrumentation.uiAutomation.rootInActiveWindow,title)==null &&
                        SystemClock.elapsedRealtime()<noticeDeadline) SystemClock.sleep(80)
                    assertNotNull(findText(instrumentation.uiAutomation.rootInActiveWindow,title))
                    while(findText(instrumentation.uiAutomation.rootInActiveWindow,vpnAction)?.isVisibleToUser!=true &&
                        SystemClock.elapsedRealtime()<noticeDeadline) SystemClock.sleep(80)
                    val root=instrumentation.uiAutomation.rootInActiveWindow
                    assertTrue("VPN and call actions should fit on screen",
                        (actions+vpnAction).all { findText(root,it)?.isVisibleToUser==true })
                    if(incoming && !tallLandscape) {
                        saveScreenshot("call-vpn-landscape.png")
                    }
                }
                click(vpnAction)
                if(landscape && incoming && !tallLandscape && clients.isNotEmpty()) {
                    val chooserTitle=context.getString(R.string.call_vpn_choose_app)
                    val chooserDeadline=SystemClock.elapsedRealtime()+5_000
                    while(findText(instrumentation.uiAutomation.rootInActiveWindow,chooserTitle)==null &&
                        SystemClock.elapsedRealtime()<chooserDeadline) SystemClock.sleep(80)
                    assertNotNull(findText(instrumentation.uiAutomation.rootInActiveWindow,chooserTitle))
                    SystemClock.sleep(350)
                    saveScreenshot("call-vpn-picker-landscape.png")
                }
                val expectedPackage=when {
                    clientToOpen!=null -> {
                        click(clientToOpen.name,scrollToFind=true)
                        clientPackage
                    }
                    clients.isNotEmpty() -> {
                        click(context.getString(R.string.call_vpn_settings))
                        "com.android.settings"
                    }
                    else -> "com.android.settings"
                }
                val settingsDeadline=SystemClock.elapsedRealtime()+5_000
                while(instrumentation.uiAutomation.rootInActiveWindow?.packageName!=expectedPackage &&
                    SystemClock.elapsedRealtime()<settingsDeadline) SystemClock.sleep(80)
                assertEquals("VPN control should open",expectedPackage,
                    instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString())
                val returnDeadline=SystemClock.elapsedRealtime()+5_000
                while(instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()!=context.packageName &&
                    SystemClock.elapsedRealtime()<returnDeadline) {
                    if(instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString()==expectedPackage) {
                        assertTrue(instrumentation.uiAutomation.performGlobalAction(
                            android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK))
                        SystemClock.sleep(500)
                    } else SystemClock.sleep(80)
                }
                assertEquals(context.packageName,instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString())
                click(context.getString(R.string.ui_close))
                val dismissalDeadline=SystemClock.elapsedRealtime()+5_000
                while(findText(instrumentation.uiAutomation.rootInActiveWindow,title)!=null &&
                    SystemClock.elapsedRealtime()<dismissalDeadline) SystemClock.sleep(80)
                val root=instrumentation.uiAutomation.rootInActiveWindow
                assertNull("Dismissed VPN notice should hide",findText(root,title))
                assertTrue("Dismissal should leave call actions visible",actions.all { findText(root,it)?.isVisibleToUser==true })
            }
        }
    }

    private fun click(text:String,scrollToFind:Boolean=false) {
        val deadline=SystemClock.elapsedRealtime()+if(scrollToFind) 15_000 else 8_000
        while(SystemClock.elapsedRealtime()<deadline) {
            if(android.os.Build.VERSION.SDK_INT>=33) instrumentation.uiAutomation.clearCache()
            val root=instrumentation.uiAutomation.rootInActiveWindow
            var node=findText(root, text)
            while(node!=null) {
                if(node.isVisibleToUser && node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
                node=node.parent
            }
            if(scrollToFind) swipeVpnPicker(root)
            SystemClock.sleep(if(scrollToFind) 240 else 80)
        }
        fun visibleLabels(node:AccessibilityNodeInfo?):List<String> = if(node==null) emptyList() else
            listOfNotNull(node.text?.toString()?.take(100),node.contentDescription?.toString()?.take(100))+
                (0 until node.childCount).flatMap { visibleLabels(node.getChild(it)) }
        fail("Кнопка не появилась: $text. Видимые подписи: "+
            visibleLabels(instrumentation.uiAutomation.rootInActiveWindow).distinct().take(20))
    }

    private fun swipeVpnPicker(root:AccessibilityNodeInfo?) {
        val context=instrumentation.targetContext
        val heading=findText(root,context.getString(R.string.call_vpn_choose_app)) ?: return
        val settings=findText(root,context.getString(R.string.call_vpn_settings)) ?: return
        val bounds=android.graphics.Rect().also(heading::getBoundsInScreen)
        val footer=android.graphics.Rect().also(settings::getBoundsInScreen)
        val x=bounds.centerX()
        val distance=footer.top-bounds.bottom
        if(distance<=0) return
        val from=bounds.bottom+distance*3/4
        val to=bounds.bottom+distance*2/5
        val swipe="input swipe $x $from $x $to 400"
        android.os.ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(swipe))
            .use { it.readBytes() }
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
