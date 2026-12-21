package app.submarine

import android.content.ContextWrapper
import android.content.Intent
import android.app.Notification
import android.app.NotificationManager
import android.net.Uri
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.Identity
import app.submarine.net.PublicGroupJoinClient
import app.submarine.ui.invitationQrBitmap
import app.submarine.ui.GroupLinkAdminDialog
import app.submarine.ui.GroupPage
import app.submarine.ui.SubmarineTheme
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.ConnectException
import java.net.HttpURLConnection
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class PublicGroupJoinDeviceTest {
    @Test fun publicLinkRoutesTheApprovedGuestWithoutCreatingContacts() = runBlocking {
        val args=InstrumentationRegistry.getArguments()
        val origin=args.getString("groupJoinOrigin").orEmpty()
        val provision=args.getString("groupJoinProvision").orEmpty()
        assumeTrue("Run with a local group-join broker",origin.isNotBlank() && provision.isNotBlank())
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"public-group-join-").toFile()
        val aliases=mutableListOf<String>()
        suspend fun client(name:String):Repository {
            val directory=File(root,name).apply { mkdir() }
            val alias="public-group-${newId()}".also(aliases::add)
            return Repository(object:ContextWrapper(context) {
                override fun getFilesDir()=directory
                override fun getDatabasePath(name:String)=File(directory,name)
            },Identity(alias)).also {
                it.load()
                assertTrue(it.ready.value)
                it.finishProfile(name,"",null)
                it.configureDisk("app:/submarine-${newId()}","https://disk.yandex.ru/d/join-$name")
            }
        }
        try {
            val admin=client("Admin")
            val member=client("Member")
            val guest=client("Guest")
            val declined=client("Declined")
            admin.addPeer(admin.parseInvitation(member.invitation()),"")
            admin.createGroup("Группа проверки",setOf(member.identity.id))
            val group=admin.state.value.groups.single().id
            val systemNotifications=context.getSystemService(NotificationManager::class.java)
            val groupNotifications=PublicGroupJoinNotifications(context.applicationContext as SubmarineApp)
            fun notice()=systemNotifications.activeNotifications.firstOrNull { it.tag=="group-applications/$group" }?.notification
            var notifications=0
            val online=AtomicBoolean(true)
            fun ownerClient()=PublicGroupJoinClient(admin,openConnection={ url ->
                if(!online.get()) throw ConnectException("Test connection unavailable")
                url.openConnection() as HttpURLConnection
            }) { id,review ->
                notifications=review.size
                groupNotifications.update(id,review)
            }
            var owner=ownerClient()
            val applicant=PublicGroupJoinClient(guest)
            assertEquals(origin,owner.configureReceiver(group,origin))
            assertEquals(origin,admin.state.value.publicGroupReceiverOrigins[group])
            val hosted="https://submarine.pythonanywhere.com"
            val renewalDay=java.time.LocalDate.of(2027,1,11).toEpochDay()
            admin.savePublicGroupReceiver(group,"$hosted/",provision,renewalDay)
            admin.load()
            assertEquals(renewalDay,admin.state.value.publicGroupReceiverRenewalDays[hosted])
            assertEquals(provision,admin.state.value.publicGroupReceiverProvisionKeys[hosted])
            owner.signOutHosting(group,hosted)
            admin.load()
            assertTrue(hosted in admin.state.value.publicGroupHostingSignedOut)
            assertEquals(hosted,admin.state.value.publicGroupReceiverOrigins[group])
            assertEquals(provision,admin.state.value.publicGroupReceiverProvisionKeys[hosted])
            admin.savePublicGroupReceiver(group,hosted,provision,renewalDay)
            assertFalse(hosted in admin.state.value.publicGroupHostingSignedOut)
            owner.saveReceiverRenewal(group,hosted,null)
            assertTrue(admin.state.value.publicGroupReceiverRenewalDays.isEmpty())
            assertEquals(origin,owner.configureReceiver(group,origin))
            val link=owner.create(group,origin,GroupLinkDuration.DAY,provision)
            assertNotNull(link.expires)
            val qrUrl=groupJoinAppLink(link.url)
            val qr=invitationQrBitmap(qrUrl,false)
            try {
                val pixels=IntArray(qr.width*qr.height)
                qr.getPixels(pixels,0,qr.width,0,0,qr.width,qr.height)
                val image=BinaryBitmap(HybridBinarizer(RGBLuminanceSource(qr.width,qr.height,pixels)))
                assertEquals(qrUrl,MultiFormatReader().decode(image).text)
            } finally { qr.recycle() }
            val cameraIntent=Intent(Intent.ACTION_VIEW,Uri.parse(qrUrl))
                .addCategory(Intent.CATEGORY_BROWSABLE).setPackage(context.packageName)
            assertEquals(MainActivity::class.java.name,cameraIntent.resolveActivity(context.packageManager)?.className)
            val parsed=applicant.preview(qrUrl)
            assertEquals("Группа проверки",parsed.descriptor.title)
            assertEquals(admin.identity.id,parsed.descriptor.admin.fingerprint)
            val declinedClient=PublicGroupJoinClient(declined)
            declinedClient.apply(parsed)
            owner.refresh()
            online.set(false)
            decideInChat(admin,group,owner,approve=false,acknowledged=false)
            assertEquals(1,notifications)
            admin.load()
            owner=ownerClient()
            owner.restoreReviews()
            owner.refresh()
            assertEquals(1,owner.pending.value.getValue(group).size)
            assertFalse(admin.state.value.invitationDecisions.single().approved)
            declinedClient.refresh()
            assertFalse(declined.state.value.outgoingGroupJoins.single().declined)
            online.set(true)
            withTimeout(40_000) {
                while(admin.state.value.invitationDecisions.isNotEmpty()) {
                    owner.refresh()
                    if(admin.state.value.invitationDecisions.isNotEmpty()) delay(500)
                }
            }
            assertTrue(admin.state.value.invitationDecisions.isEmpty())
            assertTrue(owner.pending.value[group].orEmpty().isEmpty())
            withTimeout(8_000) {
                while(declined.state.value.outgoingGroupJoins.none { it.declined }) {
                    declinedClient.refresh()
                    delay(150)
                }
            }
            assertTrue(declined.state.value.outgoingGroupJoins.single().declined)
            assertFalse(declined.identity.id in admin.state.value.groups.single().members)
            applicant.apply(parsed)
            assertTrue(guest.state.value.groups.single().invited)
            assertWaitingPage(guest,group)
            assertFalse(guest.identity.id in admin.state.value.groups.single().members)
            owner.refresh()
            assertEquals(1,notifications)
            if(systemNotifications.areNotificationsEnabled()) {
                withTimeout(3_000) { while(notice()==null) delay(50) }
                val notification=checkNotNull(notice())
                assertEquals(1,notification.number)
                assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT!=0)
                assertEquals(0,notification.flags and Notification.FLAG_AUTO_CANCEL)
            }
            assertAdminSheet(owner,admin.state.value.groups.single(),link)
            owner.revoke(link)
            assertTrue(runCatching { applicant.preview(link.url) }.isFailure)
            decideInChat(admin,group,owner,approve=true)
            assertEquals(0,notifications)
            withTimeout(3_000) { while(notice()!=null) delay(50) }
            assertNull(notice())
            val roster=admin.state.value.events.last { it.chatId==guest.identity.id && it.isGroupWire("roster") }
            val target=admin.state.value.groupDiskPeers(admin.identity.id).single { it.id==guest.identity.id }
            val sender=guest.state.value.groupDiskPeers(guest.identity.id).single { it.id==admin.identity.id }
            val bytes=codec.encodeToString(Packet(name="Admin",status="",event=roster)).encodeToByteArray()
            val sealed=admin.cloudCrypto.encrypt(target,bytes)
            val packet=codec.decodeFromString<Packet>(guest.cloudCrypto.decrypt(sender,sealed).decodeToString())
            assertEquals(roster.id,guest.receive(admin.identity.id,packet).acknowledgment)
            applicant.refresh()
            assertTrue(guest.identity.id in guest.state.value.groups.single().members)
            assertFalse(guest.state.value.groups.single().invited)
            assertTrue(guest.state.value.outgoingGroupJoins.isEmpty())
            assertFalse(admin.state.value.peers.any { it.id==guest.identity.id })
            assertFalse(guest.state.value.peers.any { it.id==admin.identity.id })
            assertEquals(origin,owner.configureContactReceiver(origin,provision))
            val contactLink=owner.createContactLink(origin,GroupLinkDuration.WEEK,provision)
            assertNull(groupJoinAddress(contactLink.url))
            val contactUrl=contactJoinAppLink(contactLink.url)
            assertNotNull(contactJoinAddress(contactUrl))
            val openContact=Intent(Intent.ACTION_VIEW,Uri.parse(contactUrl))
                .addCategory(Intent.CATEGORY_BROWSABLE).setPackage(context.packageName)
            assertEquals(MainActivity::class.java.name,openContact.resolveActivity(context.packageManager)?.className)
            applicant.apply(applicant.preview(contactUrl))
            owner.refreshContacts()
            val contactReview=owner.pendingContacts.value.single()
            assertEquals(guest.identity.id,contactReview.guest.fingerprint)
            assertFalse(guest.identity.id in admin.state.value.peers.map { it.id })
            online.set(false)
            owner.decideContact(contactReview,true)
            applicant.refreshContacts()
            assertFalse(guest.state.value.peers.any { it.id==admin.identity.id })
            admin.load()
            owner=ownerClient()
            owner.restoreReviews()
            owner.refreshContacts()
            assertEquals(contactReview,owner.pendingContacts.value.single())
            assertTrue(admin.state.value.invitationDecisions.single().approved)
            online.set(true)
            // The offline attempt reserves a 30-second retry slot. Reconnection
            // must keep polling until the durable decision becomes due again.
            withTimeout(40_000) {
                while(guest.state.value.peers.none { it.id==admin.identity.id }) {
                    owner.refreshContacts()
                    applicant.refreshContacts()
                    delay(500)
                }
            }
            assertTrue(admin.state.value.peers.any { it.id==guest.identity.id })
            assertTrue(guest.state.value.peers.any { it.id==admin.identity.id })
            assertTrue(owner.pendingContacts.value.isEmpty())
            assertTrue(guest.state.value.outgoingContactJoins.isEmpty())
            assertEquals(link.url,admin.state.value.publicGroupLinks.single().url)

            // An ordinary one-sided invitation must not block a verified reverse application.
            declined.addPeer(declined.parseInvitation(admin.invitation()),"")
            val alreadyKnown=PublicGroupJoinClient(declined)
            alreadyKnown.apply(alreadyKnown.preview(contactUrl))
            owner.refreshContacts()
            val reverse=owner.pendingContacts.value.single()
            assertEquals(declined.identity.id,reverse.guest.fingerprint)
            owner.decideContact(reverse,true)
            alreadyKnown.refreshContacts()
            assertEquals(1,declined.state.value.peers.count { it.id==admin.identity.id })
            assertTrue(admin.state.value.peers.any { it.id==declined.identity.id })
            assertTrue(declined.state.value.outgoingContactJoins.isEmpty())

            val autoGuest=client("AutoGuest")
            val autoApplicant=PublicGroupJoinClient(autoGuest)
            owner.canAutoApprove={true}
            val autoLink=owner.createContactLink(origin,GroupLinkDuration.DAY,provision,autoApprove=true)
            autoApplicant.apply(autoApplicant.preview(autoLink.url))
            owner.refreshContacts()
            autoApplicant.refreshContacts()
            assertTrue(admin.state.value.peers.any { it.id==autoGuest.identity.id })
            assertTrue(autoGuest.state.value.peers.any { it.id==admin.identity.id })
            assertEquals(1,admin.state.value.publicContactLinks.first { it.url==autoLink.url }.autoAccepted)
        } finally {
            check(root.canonicalFile.parentFile==context.cacheDir.canonicalFile)
            root.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); aliases.forEach(::deleteEntry) }
        }
    }

    private suspend fun decideInChat(repo:Repository,group:String,client:PublicGroupJoinClient,approve:Boolean,acknowledged:Boolean=true) {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val labelId=if(approve) R.string.group_proposal_approve else R.string.ui_reject
        val presented=CountDownLatch(1)
        var label=""
        fun find(node:AccessibilityNodeInfo?):AccessibilityNodeInfo? {
            if(node==null || node.isVisibleToUser && node.text?.toString()==label) return node
            for(index in 0 until node.childCount) find(node.getChild(index))?.let { return it }
            return null
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                label=activity.getString(labelId)
                activity.setContent {
                    val state by repo.state.collectAsState()
                    SubmarineTheme {
                        GroupPage(repo,state,group,open={},save={},forward={},openApplications=true,
                            onApplicationsOpened={presented.countDown()},groupJoinClient=client,embedded=true,close={})
                    }
                }
            }
            assertTrue("The group opened its request",presented.await(5,TimeUnit.SECONDS))
            withTimeout(10_000) {
                while(true) {
                    if(android.os.Build.VERSION.SDK_INT>=33) instrumentation.uiAutomation.clearCache()
                    val button=find(instrumentation.uiAutomation.rootInActiveWindow)
                    if(button!=null) {
                        val bounds=Rect().also(button::getBoundsInScreen)
                        val touchStart=SystemClock.uptimeMillis()
                        for(action in listOf(MotionEvent.ACTION_DOWN,MotionEvent.ACTION_UP)) {
                            val event=MotionEvent.obtain(touchStart,SystemClock.uptimeMillis(),action,
                                bounds.exactCenterX(),bounds.exactCenterY(),0)
                            try { instrumentation.sendPointerSync(event) } finally { event.recycle() }
                        }
                        break
                    }
                    delay(100)
                }
                if(acknowledged) {
                    while(client.pending.value[group].orEmpty().isNotEmpty()) delay(100)
                } else {
                    while(repo.state.value.invitationDecisions.none { it.group==group && it.approved==approve }) delay(100)
                    assertTrue(client.pending.value[group].orEmpty().isNotEmpty())
                    label="Ответ ожидает связи с сервером"
                    while(find(instrumentation.uiAutomation.rootInActiveWindow)==null) {
                        if(android.os.Build.VERSION.SDK_INT>=33) instrumentation.uiAutomation.clearCache()
                        delay(100)
                    }
                }
            }
        }
    }

    private fun assertWaitingPage(repo:Repository,group:String) {
        val initialState=repo.state.value
        val presented=CountDownLatch(1)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                SubmarineTheme {
                    GroupPage(repo,initialState,group,open={},save={},forward={},
                        onInvitationPresented={presented.countDown()},close={})
                }
            } }
            assertTrue("The waiting group page was presented",presented.await(5,TimeUnit.SECONDS))
        }
    }

    private fun assertAdminSheet(client:PublicGroupJoinClient,group:SubGroup,link:PublicGroupLink) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent {
                SubmarineTheme { GroupLinkAdminDialog(group,listOf(link),client,close={}) }
            } }
            var visible=false
            for(attempt in 0 until 60) {
                scenario.onActivity { activity ->
                    visible=WindowInspector.getGlobalWindowViews().any { window ->
                        val type=(window.layoutParams as? WindowManager.LayoutParams)?.type
                        window!==activity.window.decorView && window.isShown && window.width>0 && window.height>0 &&
                            type==WindowManager.LayoutParams.TYPE_APPLICATION
                    }
                }
                if(visible) break
                Thread.sleep(75)
            }
            assertTrue("Public invitation dialog was laid out",visible)
        }
    }
}
