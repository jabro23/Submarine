package app.submarine.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID

const val MAX_ATTACHMENT = 10 * 1024 * 1024
const val MAX_FRAME = 16 * 1024 * 1024
const val DEFAULT_PORT = 47473
val codec = Json { ignoreUnknownKeys = false; encodeDefaults = true }
fun newId(): String = UUID.randomUUID().toString()
fun validId(value: String): Boolean = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

@Serializable data class Peer(val id: String, val name: String, val host: String, val port: Int = DEFAULT_PORT, val status: String = "", val avatar: String = "", val diskUrl: String = "", val signingKey: String = "", val encryptionKey: String = "", val localName: String = "") { val displayName: String get() = localName.ifBlank { name } }
@Serializable data class Attachment(val id: String, val name: String, val mime: String, val size: Int, val sha256: String)
val Attachment.isGif get()=mime.equals("image/gif",ignoreCase=true) || name.endsWith(".gif",ignoreCase=true)
fun Attachment.canSaveFromQuickMenu() = isGif || mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/")
@Serializable data class ReplyReference(val messageId: String,val author: String,val excerpt: String = "",val attachmentName: String = "")
@Serializable enum class Kind { MESSAGE, EDIT, DELETE, READ, REACTION, GROUP }
@Serializable enum class OriginCaption { APP_NAME, REMAINING, NONE }
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable data class Event(
    val id: String = newId(), val chatId: String, val origin: String,
    val messageId: String = newId(), val kind: Kind = Kind.MESSAGE,
    val revision: Int = 0, val text: String = "", val timestamp: Long = System.currentTimeMillis(),
    val quote: String = "", val forwarded: Boolean = false,
    val attachment: Attachment? = null, val targetAuthor: String = "",
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val albumId: String = "",
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val replyTo: ReplyReference? = null
)
@Serializable data class CallLog(val id: String,val peer: String,val incoming: Boolean,val timestamp: Long,val durationSeconds: Long,val result: String,val connected: Boolean = durationSeconds > 0)
@Serializable enum class BubbleStyle { ROUND, CORNER, GROUPED }
@Serializable enum class WordmarkMode { PLAIN, GRADIENT, SOLID }
@Serializable data class NickTint(val rgb:Int=-1,val revision:Long=0,val mode:WordmarkMode=WordmarkMode.PLAIN,val seconds:Int=8)
internal fun NickTint.profileData(statusTime:Long?)=if(mode==WordmarkMode.PLAIN) "tint1/$revision/$rgb/${statusTime ?: 0L}"
    else "tint2/$revision/$rgb/${mode.name}/$seconds/${statusTime ?: 0L}"
internal fun parseNickTint(data:String?):NickTint? {
    if(data==null || data.length>80) return null
    val parts=data.split('/')
    if(!(parts.size==4 && parts[0]=="tint1" || parts.size==6 && parts[0]=="tint2")) return null
    val revision=parts[1].toLongOrNull()?.takeIf { it>0 && it<Long.MAX_VALUE } ?: return null
    val rgb=parts[2].toIntOrNull()?.takeIf { it in -1..0xffffff } ?: return null
    if(parts.size==4) return NickTint(rgb,revision)
    val mode=WordmarkMode.entries.find { it.name==parts[3] } ?: return null
    val seconds=parts[4].toIntOrNull()?.takeIf {it in 2..20} ?: return null
    return NickTint(rgb,revision,mode,seconds)
}
@Serializable data class PinMark(val active:Boolean,val order:Long,val actor:String)
@Serializable data class VaultState(
    val chatPins:Map<String,Map<String,PinMark>> = emptyMap(),
    val callsEnabled:Boolean=true,
    val videoShortcut:Boolean=true,val answerWithCamera:Boolean=false,val voiceMessages:Boolean=true,val voiceStartVibration:Boolean=true,val showSavedChat:Boolean=true, val chatOrder:List<String> = emptyList(), val saveGifInCache:Boolean=false, val callRecordingEnabled:Boolean=false, val incomingVideoSpeaker:Boolean=false, val experimentalVideo:Boolean=true, val profileComplete:Boolean=true, val alignMessageTextRight:Boolean=false, val showActivity:Boolean=true, val groups: List<SubGroup> = emptyList(), val deliveryMode:String="Расширенный", val name: String = "Искатель", val status: String = "На своей волне 🌊", val dark: Boolean = true, val themeMode: String = "legacy",
    val fontScale: Float = 1f, val fontStyle: String = "system", val boldText: Boolean = false,
    val checkUpdatesOnLaunch: Boolean = true,
    val customFontStyle: String = "", val customFontName: String = "",
    val peers: List<Peer> = emptyList(), val events: List<Event> = emptyList(),
    val outbox: List<String> = emptyList(), val delivered: Set<String> = emptySet(),
    val sendReadReceipts: Boolean = true, val sendTyping: Boolean = true,
    val seen: Set<String> = emptySet(),
    val hiddenMessages: Set<String> = emptySet(),
    val avatar: String = "",
    val listWallpaper: String = "", val chatWallpaper: String = "", val visualEffect: String = "off", val themePalette: String = "ocean",
    val diskPath: String = "", val diskUrl: String = "", val callHistory: List<CallLog> = emptyList(),
    val detailedSubmarine: Boolean = true,
    val autoNextAudio: Boolean = false,
    val repeatAudio: Boolean = false,
    val originAudioPlayer: Boolean = false,
    val originCaption: OriginCaption = OriginCaption.APP_NAME,
    val extraQuickActions:Boolean = false,
    val pinShortcut:Boolean = true,
    val statusActivity:Map<String,Long> = emptyMap(),
    val bubbleStyle:BubbleStyle = BubbleStyle.GROUPED,
    val mergeMinuteMessages:Boolean=false,
    val showEachMessageTime:Boolean=true,
    val secretAppearance:Boolean=false,
    val wordmarkMode:WordmarkMode=WordmarkMode.PLAIN,
    val wordmarkSeconds:Int=8,
    val nickTints:Map<String,NickTint> = emptyMap(),
    val contactVkInvites:Map<String,SharedVkInvite> = emptyMap(),
    val acceptVkInvites:Boolean=false,
    val sharedFileDays:Int = 0,
    val sharedFileFolder:String = ""
)
@Serializable data class Invitation(val version: Int = 1, val fingerprint: String, val name: String, val hosts: List<String>, val port: Int = DEFAULT_PORT, val diskUrl: String = "", val signingKey: String = "", val encryptionKey: String = "", val signature: String = "")
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable data class Packet(val version: Int = 1, val name: String, val status: String, val typing: Boolean = false, val event: Event? = null, val data: String? = null, @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val avatar: String? = null, @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val call: CallSignal? = null)
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable data class Reply(val version: Int = 1, val ack: String? = null, val name: String, val status: String, val typing: Boolean = false, @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val avatar: String = "", @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val callAck: String? = null)
data class Message(val base: Event, val text: String, val edited: Boolean, val deleted: Boolean, val delivered: Boolean, val read: Boolean,val reactions: Map<String,String> = emptyMap())

/** Only the original author may mutate a message. Tombstones always win over late edits. */
fun messages(state:VaultState,chatId:String,self:String):List<Message> =
    messages(state,chatId,self,state.events.filter { it.chatId==chatId })

internal fun messages(state:VaultState,chatId:String,self:String,events:List<Event>):List<Message> {
    val baseMessages=LinkedHashMap<Pair<String,String>,Event>()
    val edits=HashMap<Pair<String,String>,Event>()
    val attachments=HashMap<Pair<String,String>,Event>()
    val deleted=HashSet<Pair<String,String>>()
    val readIds=HashSet<String>()
    val marks=HashMap<Pair<String,String>,MutableMap<String,Event>>()
    fun newer(event:Event,previous:Event?)=previous==null || event.revision>previous.revision ||
        (event.revision==previous.revision && event.id>previous.id)
    for(event in events) {
        when(event.kind) {
            Kind.MESSAGE -> if(event.id !in state.hiddenMessages) baseMessages.putIfAbsent(event.origin to event.messageId,event)
            Kind.EDIT -> {
                val key=event.origin to event.messageId
                if(event.revision>0 && newer(event,edits[key])) edits[key]=event
                if(event.attachment!=null && newer(event,attachments[key])) attachments[key]=event
            }
            Kind.DELETE -> deleted.add(event.origin to event.messageId)
            Kind.READ -> if(event.origin==chatId && event.targetAuthor==self) readIds.add(event.messageId)
            Kind.REACTION -> {
                val actors=marks.getOrPut(event.targetAuthor to event.messageId) { HashMap() }
                if(newer(event,actors[event.origin])) actors[event.origin]=event
            }
            else -> Unit
        }
    }
    return baseMessages.map { (key,base) ->
        val edit=edits[key]
        val replacement=attachments[key]?.attachment
        Message(if(replacement==null) base else base.copy(attachment=replacement),edit?.text ?: base.text,edit!=null,key in deleted,
            base.id in state.delivered || chatId==self,base.origin==self && base.messageId in readIds,
            marks[key]?.mapValues { it.value.reactionSelection() }?.filterValues { it.isNotEmpty() }.orEmpty())
    }.sortedWith(compareBy<Message> { it.base.timestamp }.thenBy { it.base.id })
}
fun validateEvent(event: Event) {
    event.replyTo?.let { require(validId(it.messageId) && it.author.length <= 128 && it.excerpt.length <= 500 && it.attachmentName.length <= 180 && event.kind == Kind.MESSAGE) }
    require(event.albumId.isEmpty() || (validId(event.albumId) && event.kind == Kind.MESSAGE && event.attachment != null))
    require(validId(event.id) && validId(event.messageId)) { "Некорректный идентификатор" }
    require(event.revision in 0..1_000_000 && event.timestamp > 0) { "Некорректная версия" }
    if(event.kind==Kind.REACTION) require(event.text in reactionChoices || event.text.isEmpty())
    require(event.text.length <= 16_000 && event.quote.length <= 500) { "Слишком длинное сообщение" }
    require(event.kind == Kind.MESSAGE || event.kind == Kind.GROUP || (event.kind == Kind.EDIT && event.revision > 0) || event.attachment == null) { "Вложение допустимо только в сообщении" }
    require(event.kind != Kind.MESSAGE || event.revision == 0)
    event.attachment?.let {
        require(validId(it.id) && it.size in 1..MAX_ATTACHMENT && it.name.length in 1..180 && it.mime.length in 1..100)
        require(it.sha256.matches(Regex("[a-f0-9]{64}")))
    }
}

fun unreadMessages(state: VaultState, chat: String, self: String) = messages(state,chat,self)
    .filter { it.base.origin == chat && it.base.id !in state.seen && !it.deleted }

fun messageGroups(messages: List<Message>): List<List<Message>> = messages.groupBy {
    Triple(it.base.chatId,it.base.origin,(it.base.albumId.ifEmpty { it.base.id } to it.base.forwarded))
}.values.toList()

fun writeFrame(output: DataOutputStream, text: String) {
    val bytes = text.toByteArray(Charsets.UTF_8)
    require(bytes.size in 1..MAX_FRAME) { "Пакет слишком большой" }
    output.writeInt(bytes.size); output.write(bytes); output.flush()
}
fun readFrame(input: DataInputStream): String {
    val size = input.readInt()
    require(size in 1..MAX_FRAME) { "Недопустимый размер пакета" }
    val bytes = ByteArray(size); input.readFully(bytes)
    return bytes.toString(Charsets.UTF_8)
}

fun deliveryLabel(message: Message,self: String,uploaded: Set<String>): String = when {
    message.base.chatId == self -> "локально"
    message.read -> "прочитано"
    message.delivered -> "доставлено"
    message.base.id in uploaded -> "на Диске"
    else -> "в очереди"
}


internal fun orderedChatKeys(available:List<String>,preferred:List<String>):List<String> {
    val remaining=available.toMutableSet()
    return preferred.filter { remaining.remove(it) } + remaining
}
