package app.submarine

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.ProfileGroup
import app.submarine.data.Repository
import app.submarine.net.Identity
import java.io.File
import java.security.KeyStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class GroupInvitationModerationTest {
    @Test fun brokerCanRelayAModeratedInvitationWithoutAddingEitherSideAsAContact() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"group-relay-").toFile()
        val aliases=mutableListOf<String>()
        suspend fun client(name:String):Repository {
            val directory=File(root,name).apply { mkdir() }
            val alias="group-relay-${newId()}".also(aliases::add)
            return Repository(object:ContextWrapper(context) {
                override fun getFilesDir()=directory
                override fun getDatabasePath(name:String)=File(directory,name)
            },Identity(alias)).also {
                it.load()
                it.finishProfile(name,"",null)
                it.configureDisk("app:/submarine-${newId()}","https://disk.yandex.ru/d/relay-$name")
            }
        }
        suspend fun link(a:Repository,b:Repository) {
            a.addPeer(a.parseInvitation(b.invitation()),"")
            b.addPeer(b.parseInvitation(a.invitation()),"")
        }
        fun event(from:Repository,to:Repository,op:String)=from.state.value.events.last {
            it.origin==from.identity.id && it.chatId==to.identity.id && it.isGroupWire(op)
        }
        suspend fun deliver(from:Repository,to:Repository,event:Event) {
            val target=checkNotNull(from.state.value.groupDiskPeers(from.identity.id).find { it.id==to.identity.id })
            val sender=checkNotNull(to.state.value.groupDiskPeers(to.identity.id).find { it.id==from.identity.id })
            val encoded=codec.encodeToString(Packet.serializer(),Packet(name=from.state.value.name,status="",event=event))
            val sealed=from.cloudCrypto.encrypt(target,encoded.encodeToByteArray())
            val packet=codec.decodeFromString(Packet.serializer(),to.cloudCrypto.decrypt(sender,sealed).decodeToString())
            assertEquals(event.id,to.receive(from.identity.id,packet).acknowledgment)
        }
        try {
            val admin=client("Admin")
            val broker=client("Broker")
            val guest=client("Guest")
            link(admin,broker)
            link(broker,guest)
            admin.createGroup("Example",setOf(broker.identity.id))
            val group=admin.state.value.groups.single().id
            deliver(admin,broker,event(admin,broker,"invite"))
            broker.groupAction(group,"join")
            deliver(broker,admin,event(broker,admin,"join"))
            deliver(admin,broker,event(admin,broker,"roster"))

            broker.proposeGroupInvite(group,setOf(guest.identity.id))
            deliver(broker,admin,event(broker,admin,"inviteSuggest"))
            val request=admin.state.value.groups.single().invitationProposals.single()
            admin.decideGroupInviteProposal(group,request.id,true)
            deliver(admin,broker,event(admin,broker,"inviteGrant"))
            val obsolete=event(broker,guest,"inviteRelay")
            admin.revokeGroupInvitation(group,guest.identity.id)
            deliver(admin,broker,event(admin,broker,"inviteDecision"))
            deliver(admin,broker,event(admin,broker,"inviteGrant"))
            deliver(broker,guest,event(broker,guest,"inviteRelay"))
            deliver(broker,guest,obsolete)
            assertTrue(guest.state.value.groups.single().closed)
            assertTrue(runCatching { guest.groupAction(group,"join") }.isFailure)

            broker.proposeGroupInvite(group,setOf(guest.identity.id))
            deliver(broker,admin,event(broker,admin,"inviteSuggest"))
            val fresh=admin.state.value.groups.single().invitationProposals.last()
            admin.decideGroupInviteProposal(group,fresh.id,true)
            deliver(admin,broker,event(admin,broker,"inviteGrant"))
            val relay=event(broker,guest,"inviteRelay")
            val wire=codec.decodeFromString(GroupWire.serializer(),relay.text)
            val grant=codec.decodeFromString(GroupInvitationGrant.serializer(),wire.value)
            val tampered=wire.copy(value=codec.encodeToString(GroupInvitationGrant.serializer(),grant.copy(title="Forged")))
            deliver(broker,guest,relay.copy(id=newId(),text=codec.encodeToString(GroupWire.serializer(),tampered)))
            assertTrue(guest.state.value.groups.single().closed)
            deliver(broker,guest,relay)
            assertEquals("Example",guest.state.value.groups.single().title)
            guest.groupAction(group,"join")
            deliver(guest,broker,event(guest,broker,"inviteRelayAnswer"))
            deliver(broker,admin,event(broker,admin,"inviteGrantAnswer"))
            deliver(admin,guest,event(admin,guest,"roster"))
            assertTrue(guest.identity.id in guest.state.value.groups.single().members)
            assertFalse(guest.state.value.groups.single().invited)
            assertTrue(admin.state.value.peers.none { it.id==guest.identity.id })
            assertTrue(guest.state.value.peers.none { it.id==admin.identity.id })
            val saved=codec.encodeToString(ProfileGroup.serializer(),ProfileGroup(guest.state.value.groups.single()))
            val restored=codec.decodeFromString(ProfileGroup.serializer(),saved).restore()
            assertNotNull(restored.scopedInvitationPeer(guest.identity.id,admin.identity.id))
            assertTrue(restored.lines.isEmpty())

            guest.sendGroup(group,"Hello",emptyList())
            deliver(guest,admin,event(guest,admin,"say"))
            deliver(admin,guest,event(admin,guest,"line"))
            assertTrue(guest.state.value.groups.single().lines.any { it.text=="Hello" })
            val spoof=Event(chatId=admin.identity.id,origin=guest.identity.id,text="Outside group")
            assertFalse(admin.state.value.allowsScopedGroupEvent(admin.identity.id,guest.identity.id,spoof))
        } finally {
            root.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); aliases.forEach(::deleteEntry) }
        }
    }

    @Test fun delayedWithdrawAndRevokedInvitationCannotBeReplayed() = runBlocking {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(context.cacheDir.toPath(),"group-moderation-").toFile()
        val aliases=mutableListOf<String>()
        suspend fun client(name:String):Repository {
            val directory=File(root,name).apply { mkdir() }
            val alias="group-moderation-${newId()}".also(aliases::add)
            return Repository(object:ContextWrapper(context) {
                override fun getFilesDir()=directory
                override fun getDatabasePath(name:String)=File(directory,name)
            },Identity(alias)).also { it.load(); it.finishProfile(name,"",null) }
        }
        suspend fun link(a:Repository,b:Repository) {
            a.addPeer(Invitation(fingerprint=b.identity.id,name=b.state.value.name,hosts=listOf("localhost")),"localhost")
            b.addPeer(Invitation(fingerprint=a.identity.id,name=a.state.value.name,hosts=listOf("localhost")),"localhost")
        }
        fun event(from:Repository,to:Repository,op:String)=from.state.value.events.last {
            it.origin==from.identity.id && it.chatId==to.identity.id && it.isGroupWire(op)
        }
        suspend fun deliver(from:Repository,to:Repository,event:Event) {
            assertEquals(event.id,to.receive(from.identity.id,Packet(name=from.state.value.name,status="",event=event)).acknowledgment)
        }
        try {
            val admin=client("Admin")
            val member=client("Member")
            val guest=client("Guest")
            link(admin,member)
            link(admin,guest)
            link(member,guest)
            admin.createGroup("Example",setOf(member.identity.id))
            val groupId=admin.state.value.groups.single().id
            deliver(admin,member,event(admin,member,"invite"))
            member.groupAction(groupId,"join")
            deliver(member,admin,event(member,admin,"join"))
            deliver(admin,member,event(admin,member,"roster"))

            member.proposeGroupInvite(groupId,setOf(guest.identity.id))
            val request=member.state.value.groups.single().invitationProposals.single()
            val delayed=event(member,admin,"inviteSuggest")
            member.withdrawGroupInviteProposal(groupId,request.id)
            deliver(member,admin,event(member,admin,"inviteWithdraw"))
            deliver(member,admin,delayed)
            assertEquals(GroupProposalStatus.WITHDRAWN,admin.state.value.groups.single().invitationProposals.single().status)
            assertTrue(runCatching { admin.decideGroupInviteProposal(groupId,request.id,true) }.isFailure)

            member.proposeGroupInvite(groupId,setOf(guest.identity.id))
            val newRequest=member.state.value.groups.single().invitationProposals.last()
            deliver(member,admin,event(member,admin,"inviteSuggest"))
            assertTrue(runCatching { member.decideGroupInviteProposal(groupId,newRequest.id,true) }.isFailure)
            assertFalse(guest.identity.id in admin.state.value.groups.single().pending)
            admin.decideGroupInviteProposal(groupId,newRequest.id,true)
            val invitation=event(admin,guest,"invite")
            deliver(admin,guest,invitation)
            guest.groupAction(groupId,"join")
            val delayedJoin=event(guest,admin,"join")
            admin.revokeGroupInvitation(groupId,guest.identity.id)
            deliver(guest,admin,delayedJoin)
            assertFalse(guest.identity.id in admin.state.value.groups.single().members)
            deliver(admin,guest,event(admin,guest,"revokeInvite"))
            deliver(admin,guest,invitation)
            assertTrue(guest.state.value.groups.single().closed)
            deliver(admin,member,event(admin,member,"inviteDecision"))
            assertEquals(GroupProposalStatus.REVOKED,member.state.value.groups.single().invitationProposals.last().status)

            admin.inviteGroupMembers(groupId,setOf(guest.identity.id))
            deliver(admin,guest,event(admin,guest,"invite"))
            assertFalse(guest.state.value.groups.single().closed)
            guest.groupAction(groupId,"join")
            deliver(guest,admin,event(guest,admin,"join"))
            assertTrue(guest.identity.id in admin.state.value.groups.single().members)

            val removed=client("Removed")
            link(admin,removed)
            admin.inviteGroupMembers(groupId,setOf(removed.identity.id))
            admin.removePeer(removed.identity.id,history=false)
            assertTrue(removed.identity.id in admin.state.value.groups.single().pending)
            admin.revokeGroupInvitation(groupId,removed.identity.id)
            assertFalse(removed.identity.id in admin.state.value.groups.single().pending)
        } finally {
            root.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); aliases.forEach(::deleteEntry) }
        }
    }
}
