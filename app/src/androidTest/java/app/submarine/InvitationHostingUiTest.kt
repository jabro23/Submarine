package app.submarine

import android.os.SystemClock
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.ui.InvitationHostingDialog
import app.submarine.ui.ContactInvitationsDialog
import app.submarine.ui.QuickSetup
import app.submarine.ui.SettingsHome
import org.junit.Assert.assertTrue
import org.junit.Test

class InvitationHostingUiTest {
    @Test fun vpnNoticeCountsDownAndLeavesTheContentInPlace() {
        val ins=InstrumentationRegistry.getInstrumentation()
        fun bounds(label:String):Rect? {
            fun find(node:AccessibilityNodeInfo?):Rect? {
                if(node==null) return null
                if(node.text?.toString()==label && node.refresh() && node.isVisibleToUser && node.text?.toString()==label) return Rect().also(node::getBoundsInScreen)
                for(index in 0 until node.childCount) find(node.getChild(index))?.let { return it }
                return null
            }
            return find(ins.uiAutomation.rootInActiveWindow)
        }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                activity.setContent { MaterialTheme {
                    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
                        androidx.compose.material3.Text("Контрольная строка",Modifier.align(Alignment.Center))
                        app.submarine.ui.VpnNotice("test",true,null,vpnActive={true})
                    }
                } }
            }
            val title=ins.targetContext.getString(R.string.call_vpn_title)
            val limit=SystemClock.elapsedRealtime()+5000
            while(bounds(title)==null && SystemClock.elapsedRealtime()<limit) SystemClock.sleep(80)
            assertTrue(bounds(title)!=null)
            val before=checkNotNull(bounds("Контрольная строка"))
            SystemClock.sleep(3100)
            assertTrue(bounds(title)!=null)
            val hideDeadline=SystemClock.elapsedRealtime()+3400
            while(bounds(title)!=null && SystemClock.elapsedRealtime()<hideDeadline) SystemClock.sleep(100)
            assertTrue("VPN notice still visible after exit animation",bounds(title)==null)
            org.junit.Assert.assertEquals(before,bounds("Контрольная строка"))
        }
    }

    @Test fun vpnWarningIsNotRepeatedAfterReopeningGroup() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val open=androidx.compose.runtime.mutableStateOf(true)
        val group=java.util.UUID.randomUUID().toString()
        val title=ins.targetContext.getString(R.string.call_vpn_title)
        fun hasTitle(node:AccessibilityNodeInfo?):Boolean {
            if(node==null) return false
            if(node.text?.toString()==title && node.isVisibleToUser) return true
            return (0 until node.childCount).any { hasTitle(node.getChild(it)) }
        }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.onActivity { activity -> activity.setContent { MaterialTheme {
                if(open.value) app.submarine.ui.VpnNotice(group,true,null,vpnActive={true})
            } } }
            val until=SystemClock.elapsedRealtime()+5000
            while(!hasTitle(ins.uiAutomation.rootInActiveWindow) && SystemClock.elapsedRealtime()<until) SystemClock.sleep(80)
            assertTrue(hasTitle(ins.uiAutomation.rootInActiveWindow))
            screen.onActivity { open.value=false }
            SystemClock.sleep(350)
            screen.onActivity { open.value=true }
            SystemClock.sleep(1100)
            assertTrue("The warning must not replay when reentering the group",!hasTitle(ins.uiAutomation.rootInActiveWindow))
        }
    }

    @OptIn(androidx.compose.ui.InternalComposeUiApi::class)
    @Test fun renewalToggleRequiresApiAndVerifiedWebSession() {
        val account=app.submarine.core.InvitationHosting("https://submarine.pythonanywhere.com")
        val settings=androidx.compose.runtime.mutableStateOf(account)
        val root=java.util.concurrent.CompletableFuture<androidx.compose.ui.node.RootForTest>()
        fun find(node:androidx.compose.ui.semantics.SemanticsNode):androidx.compose.ui.semantics.SemanticsNode? {
            if(node.config.contains(androidx.compose.ui.semantics.SemanticsProperties.ToggleableState)) return node
            return node.children.firstNotNullOfOrNull(::find)
        }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                val repo=(activity.application as SubmarineApp).repository
                activity.setContent { MaterialTheme {
                    val view=androidx.compose.ui.platform.LocalView.current
                    androidx.compose.runtime.SideEffect { root.complete(view as androidx.compose.ui.node.RootForTest) }
                    app.submarine.ui.HostingRenewalControls(repo,settings.value,null,false) { }
                } }
            }
            val compose=root.get(5,java.util.concurrent.TimeUnit.SECONDS)
            fun checkAccess(value:app.submarine.core.InvitationHosting,expected:Boolean) {
                screen.onActivity { settings.value=value }
                repeat(40) {
                    var enabled=false
                    screen.onActivity {
                        val toggle=checkNotNull(find(compose.semanticsOwner.rootSemanticsNode))
                        enabled=!toggle.config.contains(androidx.compose.ui.semantics.SemanticsProperties.Disabled)
                    }
                    if(enabled==expected) return
                    SystemClock.sleep(100)
                }
                error("Auto-renewal switch did not reach enabled=$expected")
            }
            val api=account.copy(token="a".repeat(40))
            val verified=api.copy(webVerified=true,webCookie="session")
            checkAccess(account,false)
            checkAccess(api,false)
            checkAccess(verified,true)
            checkAccess(verified.copy(webVerified=false,webCookie=""),false)
            checkAccess(verified.copy(apiRejected=true),false)
        }
    }

    @Test fun restoredHostingShowsManagementInsteadOfLogin() = kotlinx.coroutines.runBlocking<Unit> {
        val ins=InstrumentationRegistry.getInstrumentation()
        val root=kotlin.io.path.createTempDirectory(ins.targetContext.cacheDir.toPath(),"hosting-ui").toFile()
        val context=object:android.content.ContextWrapper(ins.targetContext) { override fun getFilesDir()=root }
        val origin="https://submarine.eu.pythonanywhere.com"
        val day=java.time.LocalDate.now().toEpochDay()+14
        fun contains(node:AccessibilityNodeInfo?,text:String):Boolean {
            if(node==null) return false
            if(node.text?.toString()==text) return true
            return (0 until node.childCount).any { contains(node.getChild(it),text) }
        }
        try {
            val repo=app.submarine.data.Repository(context).also { it.load() }
            repo.configureSharedInvitationHosting(origin,"p".repeat(40),renewalDay=day)
            val restored=app.submarine.data.Repository(context).also { it.load() }
            val client=app.submarine.net.PublicGroupJoinClient(restored,readExpiry={ _,_ -> day })
            ActivityScenario.launch(MainActivity::class.java).use { screen ->
                screen.onActivity { activity -> activity.setContent {
                    MaterialTheme { InvitationHostingDialog(restored,client) {} }
                } }
                fun await(text:String) {
                    repeat(60) {
                        if(contains(ins.uiAutomation.rootInActiveWindow,text)) return
                        SystemClock.sleep(100)
                    }
                    error("Missing $text")
                }
                await("Осталось 14 дн.")
                await("Продлить сервер")
                await("Проверить сервер")
                assertTrue(!contains(ins.uiAutomation.rootInActiveWindow,"API-токен"))
                assertTrue(!contains(ins.uiAutomation.rootInActiveWindow,"Войти в аккаунт и получить API-токен"))
                client.connectHostingApi(origin,"a".repeat(40))
                await("Обновить сервер")
                await("Войти для автопродления")
                await("Осталось 14 дн.")
                assertTrue(!contains(ins.uiAutomation.rootInActiveWindow,"API-токен"))
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun hostingKeepsDeadlineOnTemporaryFailureAndRecoversApiAccess() = kotlinx.coroutines.runBlocking<Unit> {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(target.cacheDir.toPath(),"hosting-api").toFile()
        val context=object:android.content.ContextWrapper(target) { override fun getFilesDir()=root }
        val origin="https://submarine.pythonanywhere.com"
        val day=java.time.LocalDate.now().toEpochDay()+14
        try {
            val repo=app.submarine.data.Repository(context).also { it.load() }
            repo.configureSharedInvitationHosting(origin,"p".repeat(40),"a".repeat(40),day)
            var attempts=0
            val client=app.submarine.net.PublicGroupJoinClient(repo,readExpiry={ _,_ ->
                when(++attempts) {
                    1 -> throw java.net.ConnectException("Offline")
                    2 -> throw app.submarine.net.PythonAnywhereApiDenied()
                    else -> day+1
                }
            })
            assertTrue(runCatching { client.refreshHosting(force=true) }.isFailure)
            assertTrue(repo.state.value.invitationHosting?.hasApiAccess==true)
            assertTrue(repo.state.value.publicGroupReceiverRenewalDays[origin]==day)
            assertTrue(runCatching { client.refreshHosting(force=true) }.isFailure)
            assertTrue(repo.state.value.invitationHosting?.apiRejected==true)
            assertTrue(repo.state.value.publicGroupReceiverRenewalDays[origin]==day)
            client.connectHostingApi(origin,"b".repeat(40))
            client.refreshHosting()
            assertTrue(attempts==3)
            assertTrue(repo.state.value.invitationHosting?.hasApiAccess==true)
            assertTrue(repo.state.value.publicGroupReceiverRenewalDays[origin]==day+1)
            repo.signOutPublicContactHosting(origin)
            repo.load()
            assertTrue(repo.state.value.invitationHosting?.origin.isNullOrBlank())
        } finally { root.deleteRecursively() }
    }

    @Test fun loginTokenAndSharedHostingEntryAreVisible() {
        val ins=InstrumentationRegistry.getInstrumentation()
        fun contains(node:AccessibilityNodeInfo?,label:String):Boolean {
            if(node==null) return false
            if(node.isVisibleToUser && node.text?.toString()?.contains(label)==true) return true
            return (0 until node.childCount).any { contains(node.getChild(it),label) }
        }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                val app=activity.application as SubmarineApp
                activity.setContent { MaterialTheme { InvitationHostingDialog(app.repository,app.publicGroupJoin) {} } }
            }
            val labels=listOf("PythonAnywhere для групп и контактов","Войти в аккаунт и получить API-токен","Вставить")
            val deadline=SystemClock.elapsedRealtime()+8_000
            while(SystemClock.elapsedRealtime()<deadline && !labels.all { contains(ins.uiAutomation.rootInActiveWindow,it) })
                SystemClock.sleep(100)
            assertTrue(labels.all { contains(ins.uiAutomation.rootInActiveWindow,it) })
        }
    }

    @Test fun contactExchangeOpensSharedHostingAndReturns() {
        val ins=InstrumentationRegistry.getInstrumentation()
        fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
            if(node==null) return null
            if(node.isVisibleToUser && node.text?.toString()==label) return node
            for(index in 0 until node.childCount) find(node.getChild(index),label)?.let { return it }
            return null
        }
        fun waitFor(label:String):AccessibilityNodeInfo {
            val deadline=SystemClock.elapsedRealtime()+8_000
            while(SystemClock.elapsedRealtime()<deadline) {
                find(ins.uiAutomation.rootInActiveWindow,label)?.let { return it }
                SystemClock.sleep(100)
            }
            error("Missing invitation settings element: $label")
        }
        fun click(label:String) {
            var target=waitFor(label)
            while(!target.isClickable) target=checkNotNull(target.parent)
            assertTrue(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                val app=activity.application as SubmarineApp
                activity.setContent {
                    val state = app.repository.state.collectAsState()
                    MaterialTheme { ContactInvitationsDialog(state.value, app.publicGroupJoin, {}) }
                }
            }
            waitFor("Быстрый обмен контактами")
            click("PythonAnywhere для групп и контактов")
            waitFor("Войти в аккаунт и получить API-токен")
            click("Закрыть")
            waitFor("Быстрый обмен контактами")
            waitFor("PythonAnywhere для групп и контактов")
        }
    }

    @Test fun settingsSearchFindsLatinTechnologyNames() {
        val ins=InstrumentationRegistry.getInstrumentation()
        fun find(node:AccessibilityNodeInfo?,matches:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
            if(node==null) return null
            if(node.isVisibleToUser && matches(node)) return node
            for(index in 0 until node.childCount) find(node.getChild(index),matches)?.let { return it }
            return null
        }
        fun waitFor(matches:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo {
            val deadline=SystemClock.elapsedRealtime()+8_000
            while(SystemClock.elapsedRealtime()<deadline) {
                find(ins.uiAutomation.rootInActiveWindow,matches)?.let { return it }
                SystemClock.sleep(100)
            }
            error("Settings search element did not appear")
        }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            var searchLabel=""
            screen.onActivity { activity ->
                searchLabel=activity.getString(R.string.search_settings)
                activity.setContent { MaterialTheme { SettingsHome {} } }
            }
            var target=waitFor { it.contentDescription?.toString()==searchLabel }
            while(!target.isClickable) target=checkNotNull(target.parent)
            assertTrue(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            fun search(query:String) {
                val field=waitFor { it.isEditable }
                val args=Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,query) }
                assertTrue(field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,args))
            }
            search("WebRTC diagnostics")
            waitFor { it.text?.toString()=="Диагностика WebRTC и Yggdrasil" }
            search("PythonAnywhere renewal")
            waitFor { it.text?.toString()=="PythonAnywhere для групп и контактов" }
        }
    }

    @Test fun quickSetupShowsHostingNearVkTurnWithExplanation() {
        val ins=InstrumentationRegistry.getInstrumentation()
        fun find(node:AccessibilityNodeInfo?,matches:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
            if(node==null) return null
            if(node.isVisibleToUser && matches(node)) return node
            for(index in 0 until node.childCount) find(node.getChild(index),matches)?.let { return it }
            return null
        }
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            var vkTitle=""
            screen.onActivity { activity ->
                val app=activity.application as SubmarineApp
                vkTitle=activity.getString(R.string.ui_5_vk_turn_optionally)
                activity.setContent { MaterialTheme { QuickSetup(app.repository) } }
            }
            var sawEntry=false
            var sawHint=false
            var sawVk=false
            for(step in 0..24) {
                SystemClock.sleep(350)
                val root=ins.uiAutomation.rootInActiveWindow
                if(find(root) { it.text?.toString()=="PythonAnywhere для групп и контактов" }!=null) sawEntry=true
                if(find(root) { it.text?.toString()?.contains("Сервер позволяет создавать ссылки") == true }!=null) sawHint=true
                if(find(root) { it.text?.toString()==vkTitle }!=null) sawVk=true
                if(sawEntry && sawHint && sawVk) break
                if(root!=null) {
                    val bounds=Rect().also(root::getBoundsInScreen)
                    val x=bounds.centerX()
                    val from=bounds.top+(bounds.height()*.82f).toInt()
                    val to=bounds.top+(bounds.height()*.28f).toInt()
                    val command=ins.uiAutomation.executeShellCommand("input swipe $x $from $x $to 400")
                    ParcelFileDescriptor.AutoCloseInputStream(command).use { it.readBytes() }
                }
            }
            assertTrue("Visible while scrolling quick setup: hosting=$sawEntry, hint=$sawHint, VK TURN=$sawVk",sawEntry && sawHint && sawVk)
        }
    }
}
