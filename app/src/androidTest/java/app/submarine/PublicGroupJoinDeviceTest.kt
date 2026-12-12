package app.submarine

import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.Identity
import app.submarine.net.PublicGroupJoinClient
import app.submarine.ui.invitationQrBitmap
import app.submarine.ui.GroupLinkAdminDialog
import app.submarine.ui.SubmarineTheme
import com.google.zxing.BinaryBitmap
import com.google.zxing.MultiFormatReader
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.security.KeyStore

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
            admin.addPeer(admin.parseInvitation(member.invitation()),"")
            admin.createGroup("Группа проверки",setOf(member.identity.id))
            val group=admin.state.value.groups.single().id
            var notifications=0
            val owner=PublicGroupJoinClient(admin) { _,review -> notifications=review.size }
            val applicant=PublicGroupJoinClient(guest)
            assertEquals(origin,owner.configureReceiver(group,origin))
            assertEquals(origin,admin.state.value.publicGroupReceiverOrigins[group])
            val hosted="https://submarine.pythonanywhere.com"
            val renewalDay=java.time.LocalDate.of(2027,1,11).toEpochDay()
            admin.savePublicGroupReceiver(group,"$hosted/",provision,renewalDay)
            admin.load()
            assertEquals(renewalDay,admin.state.value.publicGroupReceiverRenewalDays[hosted])
            assertEquals(provision,admin.state.value.publicGroupReceiverProvisionKeys[hosted])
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
            applicant.apply(parsed)
            assertTrue(guest.state.value.groups.single().invited)
            assertFalse(guest.identity.id in admin.state.value.groups.single().members)
            owner.refresh(group)
            assertEquals(1,notifications)
            val review=owner.pending.value.getValue(group).single()
            assertAdminSheet(owner,admin.state.value.groups.single(),link)
            owner.revoke(link)
            assertTrue(runCatching { applicant.preview(link.url) }.isFailure)
            owner.decide(group,review,true)
            assertEquals(0,notifications)
            val roster=admin.state.value.events.last { it.chatId==guest.identity.id && it.isGroupWire("roster") }
            val target=admin.state.value.groupDiskPeers(admin.identity.id).single { it.id==guest.identity.id }
            val sender=guest.state.value.groupDiskPeers(guest.identity.id).single { it.id==admin.identity.id }
            val bytes=codec.encodeToString(Packet(name="Admin",status="",event=roster)).encodeToByteArray()
            val sealed=admin.cloudCrypto.encrypt(target,bytes)
            val packet=codec.decodeFromString<Packet>(guest.cloudCrypto.decrypt(sender,sealed).decodeToString())
            assertEquals(roster.id,guest.receive(admin.identity.id,packet))
            applicant.refresh()
            assertTrue(guest.identity.id in guest.state.value.groups.single().members)
            assertFalse(guest.state.value.groups.single().invited)
            assertTrue(guest.state.value.outgoingGroupJoins.isEmpty())
            assertFalse(admin.state.value.peers.any { it.id==guest.identity.id })
            assertFalse(guest.state.value.peers.any { it.id==admin.identity.id })
        } finally {
            check(root.canonicalFile.parentFile==context.cacheDir.canonicalFile)
            root.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); aliases.forEach(::deleteEntry) }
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
