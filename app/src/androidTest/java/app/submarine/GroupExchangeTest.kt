package app.submarine

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.util.Base64
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.Identity
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class GroupExchangeTest {
    @Test fun lateJoinWallpaperAttachmentsAndRemoval() = runBlocking {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(app.cacheDir,"group-test-"+newId()).apply { mkdirs() }
        suspend fun repository(label:String):Repository {
            val dir=File(root,label).apply {mkdirs()}
            return Repository(object:ContextWrapper(app){ override fun getFilesDir()=dir },Identity("submarine-test-group-"+label)).also {it.load()}
        }
        val admin=repository("admin")
        val member=repository("member")
        suspend fun connect(from:Repository,to:Repository) {
            from.addPeer(Invitation(fingerprint=to.identity.id,name="Test",hosts=listOf("127.0.0.1")),"127.0.0.1")
        }
        suspend fun deliver(from:Repository,to:Repository,event:Event) {
            val data=event.attachment?.let {Base64.encodeToString(from.attachmentBytes(from.identity.id,it),Base64.NO_WRAP)}
            to.receive(from.identity.id,Packet(name="Test",status="",event=event,data=data))
        }
        fun packet(from:Repository,op:String)=from.state.value.events.last { it.kind==Kind.GROUP && it.origin==from.identity.id && codec.decodeFromString<GroupWire>(it.text).op==op }
        val image=File(File(app.cacheDir,"exports").apply {mkdirs()},newId()+".png")
        try {
            connect(admin,member); connect(member,admin)
            admin.profile("Test","На связи")
            val sender=admin.identity.id
            assertFalse(admin.state.value.secretAppearance)
            admin.unlockAppearance()
            assertEquals(WordmarkMode.GRADIENT,admin.state.value.wordmarkMode)
            assertNull(admin.state.value.nickTints[sender])
            admin.nickTint(0x497ad0,WordmarkMode.GRADIENT,11)
            val tint=admin.state.value.nickTints.getValue(sender)
            val tintedPacket=Packet(name="Test",status="На связи",data=tint.profileData(null))
            member.receiveNickTint(sender,requireNotNull(parseNickTint(tintedPacket.data)))
            assertEquals(tint,member.state.value.nickTints[sender])
            assertFalse(member.state.value.secretAppearance)
            admin.wordmark(WordmarkMode.GRADIENT,4)
            admin.resetSecretAppearance()
            assertFalse(admin.state.value.secretAppearance)
            assertEquals(WordmarkMode.PLAIN,admin.state.value.wordmarkMode)
            assertEquals(8,admin.state.value.wordmarkSeconds)
            member.receive(sender,tintedPacket.copy(data=admin.state.value.nickTints.getValue(sender).profileData(null)))
            member.receive(sender,tintedPacket)
            assertEquals(-1,member.state.value.nickTints.getValue(sender).rgb)
            val changedAt=admin.state.value.statusActivity.getValue(sender)
            admin.profile("Test","На связи")
            assertEquals(changedAt,admin.state.value.statusActivity.getValue(sender))
            val profile=Packet(name="Test",status="На связи",data=changedAt.toString())
            member.receive(sender,profile)
            member.receive(sender,profile.copy(status="Старый статус",data=(changedAt-IDLE_ACTIVITY_MS).toString()))
            member.receive(sender,profile)
            assertEquals("На связи",member.state.value.peers.single().status)
            assertEquals(changedAt,activityTimes(member.state.value).getValue(sender))
            admin.createGroup("Test",setOf(member.identity.id))
            val id=admin.state.value.groups.single().id
            deliver(admin,member,packet(admin,"invite"))
            val bitmap=Bitmap.createBitmap(32,32,Bitmap.Config.ARGB_8888)
            image.outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)}; bitmap.recycle()
            val uri=FileProvider.getUriForFile(app,"app.submarine.files",image)
            admin.groupWallpaper(id,uri)
            admin.groupAction(id,"status","🌊 На связи")
            member.groupAction(id,"join"); deliver(member,admin,packet(member,"join"))
            deliver(admin,member,packet(admin,"roster"))
            val wallpaper=packet(admin,"wallpaper")
            deliver(admin,member,wallpaper)
            val group=member.state.value.groups.single()
            assertEquals("🌊 На связи",group.status)
            assertArrayEquals(admin.attachmentBytes(admin.identity.id,wallpaper.attachment!!),member.attachmentBytes(admin.identity.id,group.wallpaper!!))
            member.sendGroup(id,"Фото",listOf(member.importFile(uri)))
            val optimistic=member.state.value.groups.single().lines.single()
            assertTrue(optimistic.id in member.state.value.groups.single().pendingLineIds)
            assertArrayEquals(image.readBytes(),member.attachmentBytes(member.identity.id,optimistic.attachment!!))
            deliver(member,admin,packet(member,"say")); deliver(admin,member,packet(admin,"line"))
            assertTrue(member.state.value.groups.single().pendingLineIds.isEmpty())
            assertEquals(optimistic.id,member.state.value.groups.single().lines.single().id)
            val line=member.state.value.groups.single().lines.single()
            admin.send(member.identity.id,"Личный чат")
            val direct=messages(admin.state.value,member.identity.id,admin.identity.id).last()
            deliver(admin,member,direct.base)
            member.pinMessage(admin.identity.id,direct.base.id,true)
            val directPin=packet(member,"directPin")
            deliver(member,admin,directPin)
            assertTrue(admin.state.value.chatPins.getValue(member.identity.id).getValue(direct.base.id).active)
            admin.pinMessage(member.identity.id,direct.base.id,false)
            deliver(admin,member,packet(admin,"directPin"))
            deliver(member,admin,directPin.copy(id=newId()))
            assertFalse(admin.state.value.chatPins.getValue(member.identity.id).getValue(direct.base.id).active)
            assertFalse(member.state.value.chatPins.getValue(admin.identity.id).getValue(direct.base.id).active)
            member.groupAction(id,"pin","true",line.id)
            deliver(member,admin,packet(member,"pin"))
            val pinned=packet(admin,"pinState")
            deliver(admin,member,pinned)
            assertTrue(member.state.value.groups.single().pins.getValue(line.id).active)
            admin.groupAction(id,"pin","false",line.id)
            deliver(admin,member,packet(admin,"pinState"))
            deliver(admin,member,pinned.copy(id=newId()))
            assertFalse(member.state.value.groups.single().pins.getValue(line.id).active)
            admin.groupAction(id,"react","⚓",line.id)
            deliver(admin,member,packet(admin,"mark"))
            for(expected in listOf("⚓",null)) {
                admin.react(direct,"⚓")
                deliver(admin,member,admin.state.value.events.last { it.kind==Kind.REACTION })
                assertEquals(expected,messages(member.state.value,admin.identity.id,member.identity.id).last().reactions[admin.identity.id])
                member.groupAction(id,"react","⚓",line.id); deliver(member,admin,packet(member,"react"))
                deliver(admin,member,packet(admin,"mark"))
                val reactions=member.state.value.groups.single().reactions[line.id].orEmpty()
                assertEquals(expected,reactions[member.identity.id])
                assertEquals("⚓",reactions[admin.identity.id])
                assertEquals(if(expected==null) 1 else 2,reactions.values.count {it=="⚓"})
            }
            for(selection in listOf("🔥","❤️","🔥")) {
                admin.react(direct,selection)
                deliver(admin,member,admin.state.value.events.last {it.kind==Kind.REACTION})
                member.groupAction(id,"react",selection,line.id)
                deliver(member,admin,packet(member,"react"))
                deliver(admin,member,packet(admin,"mark"))
                val directSelection=messages(member.state.value,admin.identity.id,member.identity.id).last().reactions[admin.identity.id]
                val groupSelection=member.state.value.groups.single().reactions[line.id]?.get(member.identity.id)
                assertEquals(directSelection,groupSelection)
                if(selection=="❤️") assertEquals(setOf("🔥","❤️"),directSelection.reactionSet())
            }
            assertEquals("❤️",member.state.value.groups.single().reactions[line.id]?.get(member.identity.id))
            admin.send(member.identity.id,"Фото для пересылки",attachment=admin.importFile(uri))
            repeat(18) {admin.send(member.identity.id,"Номер "+it)}
            val batch=messages(admin.state.value,member.identity.id,admin.identity.id).takeLast(20)
            admin.forward(batch.reversed(),admin.identity.id)
            val saved=messages(admin.state.value,admin.identity.id,admin.identity.id)
            assertEquals(20,saved.size)
            assertEquals(batch.map {it.text},saved.map {it.text})
            assertTrue(saved.all {it.base.forwarded})
            val copied=saved.single {it.base.attachment!=null}.base.attachment!!
            assertArrayEquals(image.readBytes(),admin.attachmentBytes(admin.identity.id,copied))
            assertTrue(runCatching {admin.forward(batch+batch.first(),admin.identity.id)}.isFailure)
            assertEquals(20,messages(admin.state.value,admin.identity.id,admin.identity.id).size)
            assertEquals(member.identity.id,line.author)
            assertArrayEquals(image.readBytes(),member.attachmentBytes(admin.identity.id,line.attachment!!))
            assertTrue(runCatching {member.groupWallpaper(id,null)}.isFailure)
            admin.groupWallpaper(id,null); deliver(admin,member,packet(admin,"wallpaper"))
            deliver(admin,member,wallpaper.copy(id=newId()))
            assertNull(member.state.value.groups.single().wallpaper)
            member.groupAction(id,"editLine","Новая подпись",line.id)
            deliver(member,admin,packet(member,"editLine"))
            val edit=packet(admin,"editLine")
            deliver(admin,member,edit)
            val edited=member.state.value.groups.single().lines.single()
            assertEquals("Новая подпись",edited.text)
            member.forward(edited.asMessage(group),member.identity.id)
            val forwarded=messages(member.state.value,member.identity.id,member.identity.id).last()
            assertEquals(edited.text,forwarded.text)
            assertArrayEquals(image.readBytes(),member.attachmentBytes(member.identity.id,forwarded.base.attachment!!))
            member.forward(forwarded,id)
            deliver(member,admin,packet(member,"say"))
            deliver(admin,member,packet(admin,"line"))
            assertEquals(1,member.state.value.groups.single().forwardedLines.size)
            member.sendGroup(id,"Ответ",emptyList(),line.id)
            deliver(member,admin,packet(member,"say"))
            deliver(admin,member,packet(admin,"line"))
            val reply=member.state.value.groups.single().lines.last()
            assertEquals(edited.text,member.state.value.groups.single().replies[reply.id]?.excerpt)
            admin.removeGroupLines(id,setOf(reply.id,line.id),everyone=false)
            assertTrue(admin.state.value.groups.single().hiddenLines.containsAll(setOf(reply.id,line.id)))
            assertTrue(member.state.value.groups.single().hiddenLines.isEmpty())
            member.removeGroupLines(id,setOf(line.id))
            deliver(member,admin,packet(member,"removeLine"))
            deliver(admin,member,packet(admin,"removeLine"))
            deliver(admin,member,edit.copy(id=newId()))
            assertFalse(member.state.value.groups.single().lines.any { it.id==line.id })
            member.groupAction(id,"leave")
            assertTrue(member.state.value.groups.single().closed)
            deliver(member,admin,packet(member,"leave"))
            assertFalse(member.identity.id in admin.state.value.groups.single().members)
        } finally {image.delete();root.deleteRecursively()}
    }
}
