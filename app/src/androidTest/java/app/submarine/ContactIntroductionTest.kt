package app.submarine

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.Identity
import app.submarine.ui.SharedContactCard
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.KeyStore

class ContactIntroductionTest {
    @Test fun scanConfirmsValidInvitationAndLeavesTheSheetReadyForAnother() = runBlocking {
        withAccounts(3) { (receiver,first,second) ->
            val invitations=listOf(first.invitation(),second.invitation()).iterator()
            val owner=object:ActivityResultRegistryOwner {
                override val activityResultRegistry=object:ActivityResultRegistry() {
                    override fun <I,O> onLaunch(requestCode:Int,contract:ActivityResultContract<I,O>,input:I,options:ActivityOptionsCompat?) {
                        dispatchResult(requestCode,Activity.RESULT_OK,Intent().putExtra("SCAN_RESULT",invitations.next()))
                    }
                }
            }
            val context=InstrumentationRegistry.getInstrumentation().targetContext
            fun click(resource:Int) {
                var button=awaitText(context.getString(resource))
                while(!button.isClickable) button=checkNotNull(button.parent)
                assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                        InviteDialog(receiver,null,false,onClose={error("The sheet closed while scanning")},copy={},share={},
                            add={invite,host -> receiver.addPeer(invite,host)},requestViaGroup={_,_,_->})
                    }
                } } }
                click(R.string.ui_open_the_camera)
                awaitText(context.getString(R.string.invitation_scan_success))
                assertTrue(receiver.state.value.peers.isEmpty())
                click(R.string.ui_confirm_and_add)
                awaitText(context.getString(R.string.invitation_contact_added))
                click(R.string.ui_open_the_camera)
                awaitText(context.getString(R.string.invitation_scan_success))
                click(R.string.ui_confirm_and_add)
                awaitText(context.getString(R.string.invitation_contact_added))
                assertEquals(setOf(first.identity.id,second.identity.id),receiver.state.value.peers.map { it.id }.toSet())
            }
        }
    }

    @Test fun directContactCardRequiresConsentAndReturnsTheTargetSignedKey() = runBlocking {
        withAccounts(3) { (broker,receiver,target) ->
            connect(broker,receiver)
            connect(broker,target)
            val chat=receiver.identity.id
            broker.shareContact(chat,target.identity.id)
            val cardMessage=broker.state.value.events.last { it.kind==Kind.MESSAGE }
            deliver(broker,receiver,cardMessage)
            val card=checkNotNull(contactCard(cardMessage.text))
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                    SharedContactCard(receiver,cardMessage.text,broker.identity.id,broker.identity.id,false) {}
                } } }
                var button=awaitText("Обменяться ключами")
                while(!button.isClickable) button=checkNotNull(button.parent)
                assertTrue(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                awaitText("Запрос в очереди на отправку.")
            }
            val request=checkNotNull(receiver.sharedContactRequest(receiver.state.value.events,card))
            sendIntroduction(receiver,broker)
            assertFalse(request.id in receiver.state.value.outbox)
            sendIntroduction(broker,target)
            assertFalse(target.state.value.peers.any { it.id==receiver.identity.id })
            assertFalse(receiver.state.value.peers.any { it.id==target.identity.id })
            target.answerSharedContact(target.state.value.contactIntroductions.keys.single(),true)
            sendIntroduction(target,broker)
            sendIntroduction(broker,receiver)
            assertTrue(target.state.value.peers.any { it.id==receiver.identity.id })
            assertTrue(receiver.state.value.peers.any { it.id==target.identity.id })
        }
    }

    @Test fun sharedCardRoutesThroughGroupAdminWhenSharerIsNotAContact() = runBlocking {
        withAccounts(4) { (admin,broker,receiver,target) ->
            connect(admin,broker); connect(admin,receiver); connect(broker,target)
            admin.createGroup("Group",setOf(broker.identity.id,receiver.identity.id))
            val group=admin.state.value.groups.single().id
            for(member in listOf(broker,receiver)) {
                deliver(admin,member,groupPacket(admin,member,"invite"))
                member.groupAction(group,"join")
                deliver(member,admin,groupPacket(member,admin,"join"))
            }
            for(member in listOf(broker,receiver)) deliver(admin,member,groupPacket(admin,member,"roster"))
            try {
                broker.shareContact(group,target.identity.id)
                fail("A new contact card should only be shared in a private chat")
            } catch(_:IllegalArgumentException) {
                // Earlier versions stored group cards as plain signed messages.
            }
            broker.sendGroup(group,ContactCard(newId(),target.identity.id,target.state.value.name).asText(),emptyList())
            deliver(broker,admin,groupPacket(broker,admin,"say"))
            deliver(admin,receiver,groupPacket(admin,receiver,"line"))
            val card=checkNotNull(contactCard(receiver.state.value.groups.single().lines.last { !it.system }.text))
            receiver.requestSharedContact(group,broker.identity.id,card)
            sendIntroduction(receiver,admin); sendIntroduction(admin,broker); sendIntroduction(broker,target)
            target.answerSharedContact(target.state.value.contactIntroductions.keys.single(),true)
            sendIntroduction(target,broker); sendIntroduction(broker,admin); sendIntroduction(admin,receiver)
            assertTrue(receiver.state.value.peers.any { it.id==target.identity.id })
            assertTrue(target.state.value.peers.any { it.id==receiver.identity.id })
            val sharedFile="Файл без шифрования · fixture.iso\nhttps://disk.yandex.ru/d/test-file"
            admin.sendGroup(group,sharedFile,emptyList())
            deliver(admin,receiver,groupPacket(admin,receiver,"line"))
            assertEquals(sharedFile,receiver.state.value.groups.single().lines.last { !it.system }.text)
        }
    }

    private suspend fun connect(a: Repository,b: Repository) {
        a.addPeer(a.parseInvitation(b.invitation()),"")
        b.addPeer(b.parseInvitation(a.invitation()),"")
    }

    private fun awaitText(text:String):AccessibilityNodeInfo {
        val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
        fun find(node:AccessibilityNodeInfo?):AccessibilityNodeInfo? {
            if(node==null || node.text?.toString()==text) return node
            for(index in 0 until node.childCount) find(node.getChild(index))?.let { return it }
            return null
        }
        repeat(40) {
            if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
            find(automation.rootInActiveWindow)?.let { return it }
            Thread.sleep(100)
        }
        error("Missing card label: $text")
    }

    private suspend fun sendIntroduction(from:Repository,to:Repository)=deliver(from,to,groupPacket(from,to,"contactIntro"))

    private fun groupPacket(from:Repository,to:Repository,op:String)=from.state.value.events.last {
        it.origin==from.identity.id && it.chatId==to.identity.id && it.kind==Kind.GROUP &&
            codec.decodeFromString<GroupWire>(it.text).op==op
    }

    private suspend fun deliver(from:Repository,to:Repository,event:Event) {
        to.receive(from.identity.id,Packet(name=from.state.value.name,status="",event=event))
        from.acknowledge(event)
    }

    private suspend fun withAccounts(count: Int, test: suspend (List<Repository>) -> Unit) {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val roots=List(count) { java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(),"intro-").toFile() }
        val aliases=List(count) { "submarine-intro-test-${newId()}" }
        try {
            val repos=roots.mapIndexed { index,root ->
                val context=object:ContextWrapper(app){override fun getFilesDir():File=root}
                Repository(context,Identity(aliases[index])).also {
                    it.load(); it.finishProfile("User $index","",null)
                    it.configureDisk("app:/submarine-${newId()}","https://disk.yandex.ru/d/test-$index")
                }
            }
            test(repos)
        } finally {
            val keyStore=KeyStore.getInstance("AndroidKeyStore").apply {load(null)}
            aliases.forEach(keyStore::deleteEntry)
            roots.forEach { it.deleteRecursively() }
        }
    }
}
