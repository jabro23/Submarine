@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
package app.submarine.core

import kotlinx.serialization.Serializable

internal const val GROUP_SIZE_LIMIT=100
internal const val CONTACT_LIMIT=100
internal const val GROUP_ROSTER_TEXT_LIMIT=40_000
internal const val PROGRESSIVE_GROUP_EPOCH=1L

val reactionChoices=listOf(
    "👍","❤️","😂","🔥","😮","👎","😁","🤣",
    "🥰","😍","😘","😎","🥳","🤩","👏","🎉",
    "🙌","💪","🤝","🙏","👌","✌️","🤞","🫶",
    "🤔","👀","😏","😉","😅","🙃","🤷","🤦",
    "😢","😭","😔","🥺","😬","😱","😡","🤯",
    "💯","✅","🏆","⭐","💔","💙","🌊","⚓"
)
internal data class GroupInvitationPreview(val id:String,val title:String)

internal fun groupInvitationPreview(text:String):GroupInvitationPreview? {
    val prefix="Приглашение в группу · "
    val separator="\nsubmarine://group/"
    if(!text.startsWith(prefix)) return null
    val id=text.substringAfterLast(separator,"")
    val title=text.removePrefix(prefix).substringBeforeLast(separator)
    return if(validId(id) && title.length in 1..64) GroupInvitationPreview(id,title) else null
}

internal fun Event.isGroupInvitationNotice():Boolean = kind==Kind.MESSAGE && groupInvitationPreview(text)!=null

internal fun VaultState.groupJoinRequested(group:SubGroup,self:String):Boolean {
    if(group.relayAccepted) return true
    val inviteIndex=group.invitationEventId?.let { id -> events.indexOfLast { it.id==id } } ?: -1
    return events.subList(inviteIndex+1,events.size).any { event ->
        event.origin==self && event.chatId==group.admin && event.isGroupWire("join") &&
            runCatching { codec.decodeFromString<GroupWire>(event.text).group }.getOrNull()==group.id
    }
}

internal fun VaultState.pendingGroupInvitation(message:Message,self:String):SubGroup? {
    if(message.deleted || message.base.origin==self || message.base.origin!=message.base.chatId) return null
    val invite=groupInvitationPreview(message.text) ?: return null
    return groups.find { it.id==invite.id && it.admin==message.base.origin && it.invited && !it.closed }
        ?.takeUnless { groupJoinRequested(it,self) }
}

internal fun SubGroup.pendingContactApplicants():List<String> =
    if(closed || invited) emptyList() else contactRequests.keys.filter { it in members }

internal fun SubGroup.pendingInviteProposalCount(self: String): Int =
    if (admin == self && !closed && !invited) invitationProposals.count { it.status == GroupProposalStatus.WAITING } else 0

internal fun SubGroup.contactApplicantName(id:String):String =
    memberNames[id]?.takeIf { it.isNotBlank() } ?: lines.lastOrNull { it.author==id }?.name ?: id.take(8)

internal fun VaultState.canNotifyGroupLeave(group:SubGroup,self:String):Boolean =
    self in group.members && (peers.any { it.id==group.admin } || group.scopedInvitationPeer(self,group.admin)!=null)

internal fun String?.reactionSet():Set<String> =
    if(isNullOrEmpty()) emptySet() else split(' ').filterTo(linkedSetOf()) { it in reactionChoices }

internal fun toggleReaction(current:String?,emoji:String):String {
    val selected=current.reactionSet()
    return (if(emoji in selected) selected-emoji else selected+emoji).joinToString(" ")
}

// Older clients display the last selected emoji. Updated clients read the full selection.
internal fun Event.reactionSelection():String = if(quote.isEmpty()) text else quote.reactionSet().joinToString(" ")

@Serializable data class GroupLine(val id:String,val author:String,val name:String,val text:String,val time:Long,@kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val attachment:Attachment?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val system:Boolean=false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val album:GroupAlbumPart?=null)
@Serializable data class GroupAlbumPart(val id:String,val position:Int,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val layout:String="") {
    internal fun wireToken() = if(layout.isEmpty()) "album:$id:$position" else "album:$id:$layout:$position"
}
@Serializable data class GroupLineChange(val version:Long,val text:String? = null)
@Serializable enum class GroupProposalStatus {
    WAITING, SENT, REJECTED, WITHDRAWN, ACCEPTED, DECLINED, REVOKED
}
@Serializable data class GroupInvitationProposal(
    val id:String,val proposer:String,val target:String,val name:String,
    internal val status:GroupProposalStatus=GroupProposalStatus.WAITING,val updatedAt:Long,val relayVersion:Long=0,
    val relayAvailable:Boolean=false
)
@Serializable data class GroupDeliveryRoster(val version:Long,val members:Set<String>,val ready:Set<String> = emptySet(),val active:Boolean=false)
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable data class SubGroup(
val id:String,val admin:String,val title:String,val members:Set<String>,val pending:Set<String> = emptySet(),val invited:Boolean=false,val closed:Boolean=false,val version:Long=0,val lines:List<GroupLine> = emptyList(),val reactions:Map<String,Map<String,String>> = emptyMap(),val reactionVersions:Map<String,Long> = emptyMap(),val status:String="",val statusVersion:Long=0,val wallpaper:Attachment?=null,val wallpaperVersion:Long=0,val lineChanges:Map<String,GroupLineChange> = emptyMap(), val forwardedLines:Set<String> = emptySet(),val hiddenLines:Set<String> = emptySet(),val replies:Map<String,ReplyReference> = emptyMap(),val pendingLineIds:Set<String> = emptySet(),val memberNames:Map<String,String> = emptyMap(),val contactRequests:Map<String,String> = emptyMap(),val requestedContacts:Set<String> = emptySet(),val pins:Map<String,PinMark> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val avatar:Attachment?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val avatarVersion:Long=0,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val pendingReactions:Map<String,List<String>> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val deliveryRoster:GroupDeliveryRoster?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val directLines:Set<String> = emptySet(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val directReactionVersions:Map<String,Long> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val transportInvitations:Map<String,Invitation> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val transportAdvertisement:String = "",
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val transportRelays:Map<String,Long> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val membershipProofVersion:Long=0,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val progressiveProbes:Set<String> = emptySet(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val progressivePeers:Set<String> = emptySet(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val sharedFeedPeers:Set<String> = emptySet(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val hybridFeedProbes:Set<String> = emptySet(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val hybridFeedPeers:Set<String> = emptySet(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val invitationEventId:String?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val invitationVersion:Long=0,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val revokedInvitations:Map<String,Long> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val invitationProposals:List<GroupInvitationProposal> = emptyList(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val scopedInvitationKeys:Map<String,Invitation> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val relayBroker:String?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val relayRequest:String?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val relayExpiresAt:Long=0,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val relayAccepted:Boolean=false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val noAdminRelay:Boolean=false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val pendingRemovals:Set<String> = emptySet(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val resolvedContactRequests:Map<String,String> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val cancelledPhotos:Map<String,Set<Int>> = emptyMap()
)
@Serializable data class GroupWire(val op:String,val group:String,val value:String="",val line:GroupLine?=null,val members:Set<String> = emptySet(),val version:Long=0,val author:String="")

internal fun GroupWire.membershipBytes():ByteArray =
    ("submarine/group-membership/v1\n"+codec.encodeToString(GroupWire.serializer(),
        copy(op="roster",members=members.sorted().toSet()))).encodeToByteArray()

// Keep the newest pending directory entry per destination and membership.
// Do not alter the event log, message receipts, invitation or membership events.
internal fun VaultState.coalesceRouteUpdates(self:String):VaultState {
    if(outbox.size<2) return this
    data class Key(val peer:String,val group:String,val members:Set<String>,val op:String,val author:String,val epoch:Long)
    val latest=hashMapOf<Key,Pair<Long,String>>()
    val obsolete=hashSetOf<String>()
    for(id in outbox) {
        val event=events.eventById(id) ?: continue
        if(event.origin!=self || event.attachment!=null || !(event.isGroupWire("meshRouteRelay") ||
                event.isGroupWire("meshRoster") || event.isGroupWire("meshActive"))) continue
        val wire=runCatching { codec.decodeFromString(GroupWire.serializer(),event.text) }.getOrNull() ?: continue
        if(wire.line!=null || wire.members.isEmpty()) continue
        val key=Key(event.chatId,wire.group,wire.members,wire.op,wire.author,
            if(wire.op=="meshRouteRelay") 0L else wire.version)
        val old=latest[key]
        if(old==null || old.first<wire.version) {
            if(old!=null) obsolete+=old.second
            latest[key]=wire.version to id
        } else if(old.second!=id) obsolete+=id
    }
    return if(obsolete.isEmpty()) this else copy(outbox=outbox-obsolete)
}

internal fun Event.isGroupWire(op:String):Boolean = kind==Kind.GROUP && text.startsWith("{\"op\":\"$op\"")

private val groupMailboxContentOps=setOf("say","line","react","mark","editLine","removeLine","meshLine","meshReaction","meshAlbumCancel","albumCancel","meshRouteAck")

internal fun Event.groupMailboxContentScope():String? =
    if(groupMailboxContentOps.any(::isGroupWire)) runCatching { codec.decodeFromString<GroupWire>(text).group }.getOrNull()
    else null

internal fun Peer.hasGroupDiskKeys() = diskUrl.isNotEmpty() && signingKey.isNotEmpty() && encryptionKey.isNotEmpty()

internal fun SubGroup.groupDiskPeer(self:String,id:String):Peer? {
    if(closed || invited || self !in members || id !in members || self==id) return null
    val invite=transportInvitations[id] ?: return null
    return Peer(id,invite.name,"",diskUrl=invite.diskUrl,signingKey=invite.signingKey,encryptionKey=invite.encryptionKey)
}

internal fun SubGroup.scopedInvitationPeer(self:String,id:String):Peer? {
    if(self==id) return null
    val key=scopedInvitationKeys[id] ?: return null
    if(self!=admin && id!=admin) return null
    return Peer(id,key.name,"",diskUrl=key.diskUrl,signingKey=key.signingKey,encryptionKey=key.encryptionKey)
}

internal val groupContactOps=setOf("contactAsk","contactAccept","contactDecline")

internal fun VaultState.canSendGroupContactDirect(group:SubGroup,self:String,target:String):Boolean {
    if(diskUrl.isEmpty() || group.closed || group.invited || self==group.admin || target==group.admin || self==target ||
        self !in group.members || target !in group.members) return false
    val ready=target in group.progressivePeers || group.deliveryRoster?.let {
        it.active && it.members==group.members && self in it.ready && target in it.ready
    }==true
    return ready && (peers.any { it.id==target && it.hasGroupDiskKeys() } || group.groupDiskPeer(self,target)?.hasGroupDiskKeys()==true)
}

internal fun VaultState.groupDirectPeer(self:String,peer:String):Peer? =
    groups.firstNotNullOfOrNull { it.groupDiskPeer(self,peer)?.takeIf(Peer::hasGroupDiskKeys) }

internal fun VaultState.groupDiskPeers(self:String):List<Peer> =
    (peers.filter { it.diskUrl.isNotEmpty() }+groups.flatMap { group ->
        val active=group.transportInvitations.keys.mapNotNull { group.groupDiskPeer(self,it) }
        val scoped=group.scopedInvitationKeys.keys.mapNotNull { id ->
            val hasRoute=!group.closed && (self==group.admin && id in group.members ||
                id==group.admin && (self in group.members || group.invited && group.relayAccepted))
            val pendingDeparture=!hasRoute && (self==group.admin || id==group.admin) && events.asSequence().any {
                it.id in outbox && it.origin==self && it.chatId==id && it.kind==Kind.GROUP &&
                    runCatching { codec.decodeFromString(GroupWire.serializer(),it.text).group }.getOrNull()==group.id
            }
            if(hasRoute || pendingDeparture) group.scopedInvitationPeer(self,id) else null
        }
        active+scoped
    }).distinctBy { it.id }

internal fun VaultState.allowsScopedGroupEvent(self:String,peer:String,event:Event?):Boolean {
    if(event==null || event.kind!=Kind.GROUP) return false
    val wire=runCatching { codec.decodeFromString<GroupWire>(event.text) }.getOrNull() ?: return false
    val group=groups.find { it.id==wire.group } ?: return false
    if(wire.op in setOf("meshLine","meshReaction","meshAlbumCancel")) return group.groupDiskPeer(self,peer)!=null
    if((wire.op=="meshMembership" || wire.op=="meshRouteAck") && group.groupDiskPeer(self,peer)!=null) return true
    if(wire.op in groupContactOps && self!=group.admin && peer!=group.admin && wire.author==event.origin &&
        event.origin in setOf(self,peer) && group.groupDiskPeer(self,peer)?.hasGroupDiskKeys()==true) return true
    if(group.scopedInvitationPeer(self,peer)==null) return false
    if(self==group.admin) {
        if(event.origin==self) return wire.op in groupAdminScopedOps
        return !group.closed && peer in group.members && wire.op in groupMemberScopedOps
    }
    if(peer!=group.admin) return false
    if(event.origin==self) return wire.op in groupMemberScopedOps && (self in group.members || wire.op=="leave")
    return !group.closed && (self in group.members || group.invited && group.relayAccepted) && wire.op in groupAdminScopedOps
}

internal fun Event.isGroupRoutingControl():Boolean =
    isGroupWire("meshRoute") || isGroupWire("meshRouteRelay") || isGroupWire("meshRouteRepair") || isGroupWire("meshRoster") ||
        isGroupWire("meshReady") || isGroupWire("meshActive") || isGroupWire("roster") || isGroupWire("meshMembership") ||
        isGroupWire("meshRouteAck") ||
        isGroupWire("contactAsk") || isGroupWire("contactAccept") || isGroupWire("contactDecline") ||
        isGroupWire("revokeInvite") || isGroupWire("inviteSuggest") || isGroupWire("inviteWithdraw") ||
        isGroupWire("inviteDecision") || isGroupWire("inviteGrant") || isGroupWire("inviteRelay") ||
        isGroupWire("inviteRelayAnswer") || isGroupWire("inviteGrantAnswer")

internal fun Attachment?.isAlbumPhoto():Boolean = this?.let { it.mime.startsWith("image/") && !it.isGif }==true

// For photo packets, older clients ignore members. Keep their strict GroupLine schema intact.
internal fun GroupWire.albumPart(file:Attachment?):GroupAlbumPart? {
    if(op !in setOf("say","line","meshLine") || !file.isAlbumPhoto()) return null
    val token=members.singleOrNull { it.startsWith("album:") } ?: return null
    val id=token.removePrefix("album:").substringBefore(':')
    val position=token.substringAfterLast(':').toIntOrNull() ?: return null
    if(!validId(id) || position !in 0..9) return null
    val layout=token.substringAfter("album:$id:").substringBeforeLast(':',"")
    val plan=AlbumPlan.parse(layout)?.takeIf { it.position==position }
    return GroupAlbumPart(id,position,plan?.encode().orEmpty())
}

internal fun GroupWire.forTransport():GroupWire {
    val row=line ?: return this
    val album=row.album ?: return this
    return copy(line=row.copy(album=null),members=if(op=="line" || op=="meshLine") setOf(album.wireToken()) else members)
}

internal val groupLineOrder=compareBy<GroupLine> { it.time }.thenBy { it.id }

internal fun nextGroupLineTime(group:SubGroup,now:Long=System.currentTimeMillis()):Long =
    maxOf(now,(group.lines.lastOrNull()?.time ?: 0L).coerceAtMost(now+59_999L)+1)

internal fun groupTimelineRows(lines:List<GroupLine>):List<List<GroupLine>> {
    val ordered=if((1 until lines.size).all { groupLineOrder.compare(lines[it-1],lines[it])<=0 }) lines
        else lines.sortedWith(groupLineOrder)
    if(ordered.none { it.album!=null }) return ordered.map { listOf(it) }
    val albums=HashMap<Pair<String,String>,MutableList<GroupLine>>()
    val rows=ArrayList<List<GroupLine>>(lines.size)
    for(line in ordered) {
        val album=line.album
        if(album==null) rows.add(listOf(line))
        else albums.getOrPut(line.author to album.id) { ArrayList<GroupLine>().also { rows.add(it) } }.add(line)
    }
    albums.values.forEach { it.sortBy { part -> part.album?.position } }
    return rows
}

internal fun groupTimelineKey(row:List<GroupLine>):String {
    val first=row.first()
    return first.album?.let { "${first.author}/album/${it.id}" } ?: first.id
}

internal fun GroupLine.memberEvent(operation:String):GroupLine? {
    if(!validId(id) || name.length !in 1..32 || attachment!=null || time<=0) return null
    val change=when(operation) {
        "join" -> "присоединился к группе"
        "leave" -> "покинул группу"
        "kick" -> "был удалён из группы"
        else -> return null
    }
    return copy(author="",text="Пользователь «$name» $change.",system=true)
}

internal fun GroupLine.attachmentOwner(group:SubGroup):String =
    if(id in group.pendingLineIds || id in group.directLines) author else group.admin

fun GroupLine.asMessage(group:SubGroup) = Message(Event(id=id,messageId=id,chatId=group.id,origin=attachmentOwner(group),timestamp=time,text=text,attachment=attachment,albumId=album?.id.orEmpty(),targetAuthor=photoLayout(group),forwarded=id in group.forwardedLines),text,group.lineChanges[id]?.text!=null,false,true,false,group.reactions[id].orEmpty())

internal fun groupLineId(origin:String,eventId:String)=
    java.util.UUID.nameUUIDFromBytes((origin+"/"+eventId).toByteArray(Charsets.UTF_8)).toString()

internal fun groupLineId(event:Event)=groupLineId(event.origin,event.id)

internal fun GroupWire.relayRecipients():Set<String>? =
    members.takeIf { tokens -> tokens.any { it.startsWith("relay:") } }
        ?.mapNotNullTo(hashSetOf()) { token ->
            token.takeIf { it.startsWith("relay:") }?.removePrefix("relay:")
        }

/** Each admin fan-out packet has its own cloud upload and recipient acknowledgement. */
internal fun groupLinePackets(events:List<Event>,group:String,self:String):Map<String,List<String>> =
    groupPacketIndex(events,self)[group].orEmpty()

internal typealias GroupPacketIndex = Map<String,Map<String,List<String>>>

internal fun groupPacketIndex(events:List<Event>,self:String,previous:GroupPacketIndex=emptyMap()):GroupPacketIndex {
    val groups=previous.toMutableMap()
    val changed=mutableMapOf<String,MutableMap<String,List<String>>>()
    for(event in events) {
        if(event.kind!=Kind.GROUP || event.origin!=self) continue
        val wire=runCatching { codec.decodeFromString(GroupWire.serializer(),event.text) }.getOrNull() ?: continue
        val line=when(wire.op) {
            "say" -> groupLineId(event)
            "line","meshLine" -> wire.line?.takeIf { it.author==self }?.id ?: continue
            else -> continue
        }
        val packets=changed.getOrPut(wire.group) { groups[wire.group].orEmpty().toMutableMap() }
        packets[line]=packets[line].orEmpty()+event.id
    }
    groups.putAll(changed)
    return if(changed.isEmpty()) previous else groups
}

internal class GroupPacketHistory(private val events:List<Event>,val index:GroupPacketIndex) {
    fun update(next:List<Event>,self:String):GroupPacketHistory {
        if(next===events) return this
        val appended=if(next is EventLog) next.extends(events) else
            next.size>=events.size && next.subList(0,events.size)==events
        val result=if(appended) groupPacketIndex(next.subList(events.size,next.size),self,index)
            else groupPacketIndex(next,self)
        return GroupPacketHistory(next,result)
    }
}

internal fun groupStatusPacketIds(ids:List<String>,outbox:Set<String>,delivered:Set<String>):List<String> =
    ids.filter { it in outbox || it in delivered }

internal fun groupDelivery(ids:List<String>,uploaded:Set<String>,delivered:Set<String>,directInTransit:Set<String> = emptySet(),diskInTransit:Set<String> = emptySet()):DeliveryStage? = when {
    ids.isEmpty() -> null
    ids.all { it in delivered } -> DeliveryStage.DELIVERED
    ids.all { it in uploaded || it in delivered } -> DeliveryStage.UPLOADED
    ids.all { it in uploaded || it in delivered || it in diskInTransit } -> DeliveryStage.DISK_IN_TRANSIT
    ids.all { it in directInTransit || it in uploaded || it in delivered || it in diskInTransit } -> DeliveryStage.DIRECT_IN_TRANSIT
    ids.any { it in uploaded || it in delivered } -> DeliveryStage.PARTIAL
    ids.any { it in diskInTransit } -> DeliveryStage.DISK_IN_TRANSIT
    ids.any { it in directInTransit } -> DeliveryStage.DIRECT_IN_TRANSIT
    else -> DeliveryStage.QUEUED
}
