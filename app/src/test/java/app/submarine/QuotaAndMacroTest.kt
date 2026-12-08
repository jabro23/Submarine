package app.submarine

import app.submarine.core.*
import app.submarine.net.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class QuotaAndMacroTest {
    @Test fun directMessagesAndDeliveryDotsAreDefaults() {
        val defaults=codec.decodeFromString<VaultState>("{}")
        assertTrue(defaults.internetMessages)
        assertEquals("Пузырьки",defaults.deliveryMode)
        val custom=defaults.copy(internetMessages=false,deliveryMode="Галочки",typingStatusBelowComposer=false,saveGifInCache=false)
        assertTrue(defaults.typingStatusBelowComposer)
        assertTrue(defaults.saveGifInCache)
        assertTrue(defaults.showContactFolders)
        assertTrue(defaults.tapSwitchRecordingMode)
        assertFalse(codec.decodeFromString<VaultState>("""{"tapSwitchRecordingMode":false}""").tapSwitchRecordingMode)
        assertFalse(codec.decodeFromString<VaultState>("""{"showContactFolders":false}""").showContactFolders)
        assertEquals(custom,codec.decodeFromString<VaultState>(codec.encodeToString(VaultState.serializer(),custom)))
    }

    @Test fun extraGlassIsTheDefaultAndAnExplicitChoiceIsPreserved() {
        assertEquals(GlassStyle.EXTRA,codec.decodeFromString<VaultState>("{}").glassStyle)
        assertEquals(GlassStyle.STRONG,codec.decodeFromString<VaultState>("""{"glassStyle":"STRONG"}""").glassStyle)
        assertEquals(GlassStyle.CLASSIC,codec.decodeFromString<VaultState>("""{"glassStyle":"CLASSIC"}""").glassStyle)
        assertEquals(GlassHighlight.VOLUME,codec.decodeFromString<VaultState>("{}").glassHighlight)
        assertEquals(GlassHighlight.ORIGINAL,codec.decodeFromString<VaultState>("""{"glassHighlight":"ORIGINAL"}""").glassHighlight)
        assertTrue(codec.decodeFromString<VaultState>("{}").glassOutline)
        assertFalse(codec.decodeFromString<VaultState>("""{"glassOutline":false}""").glassOutline)
    }

    @Test fun quotaDistinguishesWarningCriticalAndFull() {
        val total=1024L*1024*1024
        assertEquals(DiskQuotaLevel.NORMAL,DiskQuota(total,total*89/100).level)
        assertEquals(DiskQuotaLevel.LOW,DiskQuota(total,total*92/100).level)
        assertEquals(DiskQuotaLevel.CRITICAL,DiskQuota(total,total*95/100).level)
        assertEquals(DiskQuotaLevel.FULL,DiskQuota(total,total).level)
        assertEquals(DiskQuotaLevel.FULL,DiskQuotaStatus(quota=DiskQuota(total,0),knownFull=true).level)
    }

    @Test fun appUsageCountsPaginatedExchangeAndShareFilesOnly()=runBlocking {
        val exchange="submarine-${newId()}"
        val mailbox="c-"+"a".repeat(32)
        val share="submarine-share-${newId()}-report.pdf"
        val root="app:/"
        val pairPath="$root$exchange/$mailbox"
        val calls=mutableListOf<Pair<String,Int>>()
        val reader:suspend (String,Int)->DiskUsagePage={ path,offset ->
            calls.add(path to offset)
            when(path to offset) {
                root to 0 -> DiskUsagePage(listOf(DiskUsageEntry(exchange,true,null),DiskUsageEntry("Aqwa",true,null)),4)
                root to 2 -> DiskUsagePage(listOf(DiskUsageEntry(share,false,20),DiskUsageEntry("personal.jpg",false,1000)),4)
                "$root$exchange" to 0 -> DiskUsagePage(listOf(DiskUsageEntry(mailbox,true,null)),1)
                pairPath to 0 -> DiskUsagePage(listOf(DiskUsageEntry("${newId()}.bin",false,15),DiskUsageEntry("${newId()}.meta",true,null)),2)
                else -> error("Unexpected request")
            }
        }
        assertEquals(DiskAppUsage(35,false),countDiskAppUsage(readPage=reader))
        assertEquals(4,calls.size)
        assertEquals(DiskAppUsage(20,true),countDiskAppUsage(maxPages=2,readPage=reader))
    }

    @Test fun macroMessagesFreezeValuesButPublishedProfilesUpdateWithoutActivity() {
        val now=1_800_000_000_000L
        val author=newId()
        val reader=newId()
        val peer=Peer(author,"Author","",status="Previous status")
        val config=codec.decodeFromString<ChatMacro>("""{"name":"Radiation","variable":"radiation","source":{"file":"radiation.json","field":"dose","refreshSeconds":300}}""")
        config.validate()
        assertTrue(config.command.isEmpty())
        val key=requireNotNull(config.source).cacheKey
        val template="Dose {{radiation}}"
        val sender=VaultState(status=template,macroProfileRevision=now,
            chatMacros=listOf(InstalledChatMacro(config,true)),
            macroSourceValues=mapOf(key to MacroValue("0.11",now,now)))
        val message=sender.snapshotMessage(template)
        val receiver=VaultState(peers=listOf(peer),statusActivity=mapOf(author to now-1000))
        val initial=receiver.acceptMacroPublication(author,reader,requireNotNull(sender.macroPublication(reader,author)),now)
        val later=now+300_000
        val changed=sender.copy(macroSourceValues=mapOf(key to MacroValue("0.25",later,later)))
        val updated=initial.acceptMacroPublication(author,reader,requireNotNull(changed.macroPublication(reader,author)),later)
        assertEquals("Dose 0.11",message)
        assertEquals("Dose 0.11",initial.peerMacroStatus(peer,now).text)
        assertEquals("Dose 0.25",updated.peerMacroStatus(peer,later).text)
        assertTrue(updated.peerMacroStatus(peer,later+361_000).stale)
        assertEquals(receiver.statusActivity,updated.statusActivity)
        assertEquals(receiver.events,updated.events)
        val cleared=changed.copy(status="",macroProfileRevision=later)
        val clearedStatus=updated.acceptMacroPublication(author,reader,requireNotNull(cleared.macroPublication(reader,author)),later)
        assertEquals("",clearedStatus.peerMacroStatus(peer,later).text)
    }

    @Test fun groupVariablesArePublishedToMembersAndOnlyAcceptedFromTheAdmin() {
        val now=1_800_000_000_000L
        val admin=newId()
        val member=newId()
        val otherMember=newId()
        val group=SubGroup(newId(),admin,"Group",setOf(admin,member,otherMember),status="Dose {{radiation}}")
        val config=ChatMacro("Radiation",variable="radiation",source=ChatMacroSource("radiation.json","dose"))
        val sender=VaultState(groups=listOf(group),chatMacros=listOf(InstalledChatMacro(config,true)),
            macroSourceValues=mapOf(requireNotNull(config.source).cacheKey to MacroValue("0.11",now,now)))
        assertNull(sender.macroPublication(newId(),admin))
        val publication=requireNotNull(sender.macroPublication(member,admin))
        val receiver=VaultState(groups=listOf(group),peers=listOf(Peer(admin,"Admin",""),Peer(otherMember,"Member","")))
        val rejected=receiver.acceptMacroPublication(otherMember,member,publication,now)
        assertTrue(rejected.groupStatus(group,member,now).unavailable)
        val accepted=receiver.acceptMacroPublication(admin,member,publication,now)
        assertEquals("Dose 0.11",accepted.groupStatus(group,member,now).text)
        assertEquals(receiver.groups,accepted.groups)
    }

    @Test fun automaticCleanupOnlySelectsOldDeliveredOwnAttachments() {
        val now=1_800_000_000_000L
        val attachment=Attachment(newId(),"photo.jpg","image/jpeg",100,"0".repeat(64))
        val old=Event(chatId="peer",origin="me",timestamp=now-31L*24*60*60*1000,attachment=attachment)
        assertTrue(eligibleDiskAttachmentCopy(old,"me",setOf(old.id),emptySet(),now))
        assertFalse(eligibleDiskAttachmentCopy(old.copy(text="Caption"),"me",setOf(old.id),emptySet(),now))
        assertFalse(eligibleDiskAttachmentCopy(old,"me",setOf(old.id),setOf(old.id),now))
        assertFalse(eligibleDiskAttachmentCopy(old,"me",emptySet(),emptySet(),now))
        assertFalse(eligibleDiskAttachmentCopy(old.copy(origin="peer"),"me",setOf(old.id),emptySet(),now))
        assertFalse(eligibleDiskAttachmentCopy(old.copy(timestamp=now),"me",setOf(old.id),emptySet(),now))
        assertFalse(eligibleDiskAttachmentCopy(old.copy(attachment=attachment.copy(mime=LINK_PREVIEW_MIME)),"me",setOf(old.id),emptySet(),now))
    }

    @Test fun macrosMatchWholeCommandsAndRejectReplaysAndFlooding() {
        val now=1_800_000_000_000L
        val definition=ChatMacro("Radiation","/rad","Dose {value}",source=ChatMacroSource("radiation.json","dose",600))
        definition.validate()
        val installed=InstalledChatMacro(definition,true,number="0.11",publishedNumber="0.10")
        val state=VaultState(chatMacros=listOf(installed),status="Dose {macro:rad} µSv/h")
        assertEquals(installed,matchingMacro(state,"/rad",false,now,now))
        assertNull(matchingMacro(state,"/rad extra",false,now,now))
        assertNull(matchingMacro(state,"/rad",true,now,now))
        assertNull(matchingMacro(state,"/rad",false,now-300_000,now))
        assertNull(matchingMacro(state.copy(lastMacroReplyAt=now-1000),"/rad",false,now,now))
        assertNull(matchingMacro(state.copy(chatMacros=listOf(installed.copy(lastReplyAt=now-20_000))),"/rad",false,now,now))
        assertEquals("Dose 0.10 µSv/h",state.publishedStatus())
        assertEquals("Dose — µSv/h",state.copy(chatMacros=emptyList()).publishedStatus())
        assertThrows(IllegalArgumentException::class.java) { definition.copy(source=ChatMacroSource("../private.json","dose")).validate() }
        assertThrows(IllegalArgumentException::class.java) { definition.copy(reply="/another").validate() }
    }
}
