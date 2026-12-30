package app.submarine.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.DataInputStream
import java.io.DataOutputStream
import java.util.UUID

const val MAX_ATTACHMENT_MIB = 20
const val MAX_HEADER_EQUALIZER_BLUR_DP = 12f
const val MAX_ATTACHMENT = MAX_ATTACHMENT_MIB * 1024 * 1024
const val MAX_FRAME = 29 * 1024 * 1024
const val MAX_ENVELOPE = MAX_FRAME + 1024 * 1024
const val DEFAULT_PORT = 47473
val codec = Json { ignoreUnknownKeys = false; encodeDefaults = true }
// Decode optional additions on authenticated transport envelopes. Keep local
// formats and canonical encoding of signed data strict.
internal val transportCodec = Json(codec) { ignoreUnknownKeys = true }
fun newId(): String = UUID.randomUUID().toString()
fun validId(value: String): Boolean = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

@Serializable data class Peer(val id: String, val name: String, val host: String, val port: Int = DEFAULT_PORT, val status: String = "", val avatar: String = "", val diskUrl: String = "", val signingKey: String = "", val encryptionKey: String = "", val localName: String = "",
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val yggdrasilKey:String="") {
    val displayName: String get() = localName.ifBlank { name }
}
@Serializable data class Attachment(val id: String, val name: String, val mime: String, val size: Int, val sha256: String)
internal const val VIDEO_CIRCLE_MIME = "video/x-submarine-circle"
internal val Attachment.isVideoCircle get() = mime == VIDEO_CIRCLE_MIME
val Attachment.isGif get()=mime.equals("image/gif",ignoreCase=true) || name.endsWith(".gif",ignoreCase=true)
fun Attachment.canSaveFromQuickMenu() = isGif || mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/")
@Serializable data class ReplyReference(val messageId: String,val author: String,val excerpt: String = "",val attachmentName: String = "")
@Serializable enum class Kind { MESSAGE, EDIT, DELETE, READ, REACTION, GROUP }
enum class ChatShortcut(val title:String) {
    CALL("Аудиозвонок"), VIDEO("Видеозвонок"), PIN("Закрепления"), FAVORITES("Избранное"), ATTACH("Вложения")
}
fun orderedShortcuts(saved:List<String>):List<ChatShortcut> =
    (saved.mapNotNull { name -> ChatShortcut.entries.find { it.name==name } }+ChatShortcut.entries).distinct()

@Serializable enum class OriginCaption { APP_NAME, REMAINING, NONE }
@Serializable enum class CircleBubbles(val title: String) {
    AUDIO("По громкости звука"), SUBTLE("Ненавязчиво"), OFF("Выключены")
}
@Serializable enum class HolidayMode(val title: String) {
    AUTO("Авто"), CUSTOM("Вручную"), OFF("Выключено")
}
@Serializable enum class GarlandStyle(val title: String) {
    WARM("Тёплые огни"), COLOR("Цветные лампочки"), ICE("Ледяные звёзды")
}
@Serializable enum class GarlandMotion(val title: String) {
    STEADY("Постоянный свет"), GLOW("Мягкое мерцание"), WAVE("Бегущая волна")
}
@Serializable enum class ScrollMediaMode { AUTO, PAUSE, PLAY }
@Serializable data class HolidayAppearance(
    val mode: HolidayMode = HolidayMode.AUTO,
    val style: GarlandStyle = GarlandStyle.WARM,
    val motion: GarlandMotion = GarlandMotion.GLOW,
    val hat: Boolean = true,
    val snow: Boolean = true
)
@Serializable enum class VideoPortholeStyle(val title:String,val bolts:Int,val rimFraction:Float,val boltFraction:Float) {
    THIN("Тонкое",8,.11f,.032f),
    DOUBLE("Двойное",12,.16f,.027f),
    MATTE("Матовое",6,.20f,.052f)
}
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
@Serializable enum class PetKind { CAT, OCTOPUS, DANCER }
@Serializable enum class GlassStyle { CLASSIC, SOFT, MEDIUM, STRONG, EXTRA }
@Serializable enum class GlassHighlight { ORIGINAL, VOLUME }
@Serializable enum class PopupGlassSource { SCREEN, WALLPAPER }
@Serializable enum class ConversationChrome { CLASSIC, FLOATING }
@Serializable enum class HeaderEqualizerEffect { NONE, SHIMMER, WAVE }
@Serializable enum class ConnectionBezelRange(val minutes:Int) {
    MINUTES_15(15), MINUTES_30(30), MINUTES_40(40), MINUTES_60(60), HOURS_2(120), HOURS_3(180), HOURS_6(360), HOURS_12(720), HOURS_24(1440)
}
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
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable data class ContactFolder(val id:String,val name:String,val emoji:String,val members:Set<String> = emptySet(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val order:List<String> = emptyList())
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable data class VaultState(
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    internal val publicGroupLinks:List<PublicGroupLink> = emptyList(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    internal val outgoingGroupJoins:List<OutgoingGroupJoin> = emptyList(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    internal val outgoingContactJoins:List<OutgoingGroupJoin> = emptyList(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    internal val publicContactLinks:List<PublicGroupLink> = emptyList(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    internal val publicContactOrigin:String?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    internal val invitationHosting:InvitationHosting?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    internal val invitationDecisions:List<InvitationDecision> = emptyList(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    internal val invitationReviews:Map<String,List<GroupJoinReview>> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    internal val publicGroupReceiverOrigins:Map<String,String> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    internal val publicGroupReceiverRenewalDays:Map<String,Long> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    internal val publicGroupReceiverProvisionKeys:Map<String,String> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    internal val publicGroupHostingSignedOut:Set<String> = emptySet(),
    val showDirectDeliveryIndicator:Boolean=true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val showContactFolders:Boolean=true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val showChatsCategoryLabel:Boolean=true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val showCustomCategoryLabels:Boolean=true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val contactFolders:List<ContactFolder> = emptyList(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val wallpaperBrightness:Map<String,Float> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val wallpaperPanelOpacity:Map<String,Float> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val lastVideoMode:Boolean=false,
    val chatPins:Map<String,Map<String,PinMark>> = emptyMap(),
    val callsEnabled:Boolean=true,
    val videoShortcut:Boolean=true,val answerWithCamera:Boolean=false,val voiceMessages:Boolean=true,val voiceStartVibration:Boolean=true,val showSavedChat:Boolean=true, val chatOrder:List<String> = emptyList(), val saveGifInCache:Boolean=true, val callRecordingEnabled:Boolean=false, val incomingVideoSpeaker:Boolean=false, val experimentalVideo:Boolean=true, val profileComplete:Boolean=true, val alignMessageTextRight:Boolean=false, val showActivity:Boolean=true, val groups: List<SubGroup> = emptyList(), val showPendingCount:Boolean=false, val keepOnline:Boolean=true, val backgroundPollSeconds:Int=15, val deliveryMode:String="Пузырьки", val name: String = "Искатель", val status: String = "На своей волне 🌊", val dark: Boolean = true, val themeMode: String = "legacy",
    val fontScale: Float = 1f, val fontStyle: String = "system", val boldText: Boolean = false,
    val checkUpdatesOnLaunch: Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val videoCircles: Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val holdVideoCircle: Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.ALWAYS) val circleTelephoto:Boolean=true,
    val rememberCircleCamera:Boolean=false,
    val lastCircleCamera:String?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.ALWAYS) val circleStabilization:Boolean=true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val showTransportNotices:Boolean=false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val separateReactions:Boolean=false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val loopHistoryMedia: Boolean = true,
    val tapSwitchRecordingMode: Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val videoPorthole: VideoPortholeStyle = VideoPortholeStyle.DOUBLE,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val circleBubbles: CircleBubbles = CircleBubbles.AUDIO,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val holiday: HolidayAppearance = HolidayAppearance(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val wallpaperPanelBlur: Map<String, Float> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val interfaceBlurEnabled: Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val interfaceBlur: Float = 8f,
    val glassStyle: GlassStyle = GlassStyle.EXTRA,
    val glassOutline: Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val glassHighlight: GlassHighlight = GlassHighlight.VOLUME,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val contactIntroductions: Map<String, ContactIntroduction> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val attachmentInsideComposer: Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val blurMessageBubbles: Boolean = true,
    val customFontStyle: String = "", val customFontName: String = "",
    val peers: List<Peer> = emptyList(), val events: List<Event> = emptyList(),
    val outbox: List<String> = emptyList(), val delivered: Set<String> = emptySet(),
    val sendReadReceipts: Boolean = true,
    // Kept so existing encrypted history remains readable by the strict codec.
    val sendTyping: Boolean = true,
    val seen: Set<String> = emptySet(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val localTimelineTimes: Map<String,Long> = emptyMap(),
    val hiddenMessages: Set<String> = emptySet(),
    val avatar: String = "",
    val listWallpaper: String = "", val chatWallpaper: String = "", val visualEffect: String = "off", val themePalette: String = "ocean",
    val diskPath: String = "", val diskUrl: String = "", val callHistory: List<CallLog> = emptyList(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val diskHistoryCutoff: Long = 0L,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val diskHistoryContacts: Map<String,Long> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val diskHistoryPending: Set<String> = emptySet(),
    val backupTextHistory:Boolean = true,
    val backupSentAttachments:Boolean = false,
    // Older vaults contain this field and use strict JSON decoding.
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    private val detailedSubmarine: Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val roundedSubmarine: Boolean = true,
    val animateCompactSubmarine:Boolean=true,
    val contactSubmarineRim:Boolean=false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val contactSubmarineTimer:Boolean=true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val connectionBezelRange:ConnectionBezelRange=ConnectionBezelRange.HOURS_3,
    val contactSubmarinePorthole:Boolean=false,
    val contactSubmarineShine:Boolean=true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val contactSubmarineRelief:Boolean=true,
    val conversationWallpaperAccent:Boolean=true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val outgoingBubbleTint:Int=-1,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val incomingBubbleTint:Int=-1,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val scrollMediaMode:ScrollMediaMode=ScrollMediaMode.AUTO,
    val autoNextAudio: Boolean = false,
    val repeatAudio: Boolean = false,
    val originAudioPlayer: Boolean = false,
    val originCaption: OriginCaption = OriginCaption.APP_NAME,
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    // Retained for strict decoding of profiles saved with the retired Origin option.
    private val originSplitPlayer: Boolean = false,
    val extraQuickActions:Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val zoomMessageMenu:Boolean=true,
    val pinShortcut:Boolean = true,
    val favoriteShortcut:Boolean = false,
    val attachmentShortcut:Boolean = false,
    val shortcutOrder:List<String> = emptyList(),
    val chatFavorites:Map<String,List<String>> = emptyMap(),
    val statusActivity:Map<String,Long> = emptyMap(),
    val contactPresence:Map<String,Long> = emptyMap(),
    val sendTypingStatus:Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val typingStatusBelowComposer:Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val internetMessages:Boolean = true,
    val yggdrasilEnabled:Boolean = true,
    val yggPeerSettings:app.submarine.net.YggPeerSettings = app.submarine.net.YggPeerSettings(),
    val directMessagePriority:DirectMessagePriority = DirectMessagePriority.AUTO,
    val chatIdlePolicy:ChatIdlePolicy = ChatIdlePolicy(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val directProbeOnOpen:Boolean = false,
    val cacheDecryptedAttachments:Boolean = false,
    val attachmentCacheRetentionHours:Int = 168,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val autoOffloadAttachments:Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val attachmentCleanupPending:Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val attachmentOriginalLimitMiB:Int = 0,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val attachmentStoragePolicy:AttachmentStoragePolicy = AttachmentStoragePolicy(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val emergencyAttachmentDeletes:Set<String> = emptySet(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val unusedCleanupPending:Boolean = false,
    val cleanDiskCopiesAtQuota:Boolean = true,
    val chatMacros:List<InstalledChatMacro> = emptyList(),
    val showComposerMacros:Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val showComposerServiceCommands:Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val weatherMacroEnabled:Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val petMacrosEnabled:Boolean = false,
    val enabledPetKinds:Set<PetKind>? = null,
    val activePets:Map<PetKind,String> = emptyMap(),
    val preferredDancer:String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val trainMacro:TrainMacroOptions = TrainMacroOptions(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val trainMacroValues:Map<String,MacroValue> = emptyMap(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val autoMacroEmoji:Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val autoMacroUnits:Boolean = false,
    val macroSourceValues:Map<String,MacroValue> = emptyMap(),
    val macroReceived:Map<String,Map<String,MacroValue>> = emptyMap(),
    val macroProfiles:Map<String,MacroProfileTemplate> = emptyMap(),
    val macroProfileRevision:Long = 0,
    val macroDefinitionsChangedAt:Long = 0,
    val lastMacroReplyAt:Long = 0,
    val lastMacroStatusAt:Long = 0,
    val showAudioPlayhead:Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val showHeaderEqualizer:Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val headerEqualizerColor:Int = -1,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val headerEqualizerIntensity:Float = .80f,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val headerEqualizerBlur:Float = 3f,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val headerEqualizerEffect:HeaderEqualizerEffect = HeaderEqualizerEffect.SHIMMER,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val showHeaderTrackDetails:Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val showHeaderTrackBitrate:Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    @kotlinx.serialization.SerialName("telemostEnabled")
    private val retiredMeetingOption:Boolean = true,
    val autoRotateScreen:Boolean = true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val forceAutoRotateScreen:Boolean = false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    @kotlinx.serialization.SerialName("showRotationShortcut")
    private val retiredRotationPreference:Boolean = false,
    val oceanWallpaperEnabled:Boolean = true,
    val listOceanWallpaperEnabled:Boolean = true,
    val invertLightOceanWallpaper:Boolean = false,
    val invertDarkOceanWallpaper:Boolean = false,
    val chatCardOpacity:Float=.70f,
    val compactChatList:Boolean=true,
    val popupGlassSource:PopupGlassSource=PopupGlassSource.SCREEN,
    val conversationChrome:ConversationChrome=ConversationChrome.FLOATING,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val conversationChromeMigrated:Boolean=false,
    val showContactRowBackground:Boolean=true,
    val unreadCardWater:Boolean=true,
    val sharePushDeviceStatistics:Boolean=true,
    val showCallRoute:Boolean=false,
    val showFloatingVideoDuration:Boolean=true,
    val redUnreadBadges:Boolean=false,
    val conversationAlerts:Map<String,ConversationAlert> = emptyMap(),
    val groupUnread:Map<String,Set<String>> = emptyMap(),
    val groupReadIds:Map<String,Set<String>>? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val unreadReactions:Map<String,List<UnreadReaction>> = emptyMap(),
    val messageRoutes:Map<String,MessageRoute> = emptyMap(),
    val bubbleStyle:BubbleStyle = BubbleStyle.ROUND,
    val mergeMinuteMessages:Boolean=false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val largeReactions:Boolean=false,
    val showEachMessageTime:Boolean=true,
    val showMessageActionLabels:Boolean=true,
    val openKeyboardOnReply:Boolean=true,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val closeFloatingVideoOnEnd:Boolean=true,
    val closeVoicePlayerOnEnd:Boolean=true,
    val secretAppearance:Boolean=false,
    val wordmarkMode:WordmarkMode=WordmarkMode.PLAIN,
    val wordmarkSeconds:Int=8,
    val nickTints:Map<String,NickTint> = emptyMap(),
    val contactVkInvites:Map<String,SharedVkInvite> = emptyMap(),
    val acceptVkInvites:Boolean=false,
    val vkInvitePreferenceSet:Boolean=false,
    val sharedFileDays:Int = 0,
    val sharedFileFolder:String = "",
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val shareReceipts:List<String> = emptyList()
)
internal const val OCEAN_WALLPAPER="builtin-ocean"
internal val String.isOceanWallpaper get()=startsWith("$OCEAN_WALLPAPER/")
internal val VaultState.conversationWallpaper get() =
    chatWallpaper.ifEmpty { if(oceanWallpaperEnabled) "$OCEAN_WALLPAPER/$themePalette" else "" }
internal val VaultState.effectiveListWallpaper get() =
    listWallpaper.ifEmpty { if(listOceanWallpaperEnabled) "$OCEAN_WALLPAPER/$themePalette" else "" }
internal fun VaultState.conversationWallpaperBrightness(screen:String,builtIn:Boolean) =
    wallpaperBrightness[screen] ?: if(builtIn) .80f else .45f

internal const val CONVERSATION_PANEL_OPACITY="conversation-panels"
internal val VaultState.conversationPanelOpacity:Float
    get() = (wallpaperPanelOpacity[CONVERSATION_PANEL_OPACITY] ?: wallpaperPanelOpacity["chat-top"]
        ?: wallpaperPanelOpacity["group-top"] ?: wallpaperPanelOpacity["chat-bottom"]
        ?: wallpaperPanelOpacity["group-bottom"] ?: .62f).coerceIn(0f,1f)

@Serializable data class Invitation(val version: Int = 1, val fingerprint: String, val name: String, val hosts: List<String>, val port: Int = DEFAULT_PORT, val diskUrl: String = "", val signingKey: String = "", val encryptionKey: String = "", val signature: String = "")
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable data class Packet(val version: Int = 1, val name: String, val status: String, val typing: Boolean = false, val event: Event? = null, val data: String? = null, @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val avatar: String? = null, @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val call: CallSignal? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val macros:MacroPublication?=null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val yggEndpoint:String?=null)
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable data class Reply(val version: Int = 1, val ack: String? = null, val name: String, val status: String, val typing: Boolean = false, @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val avatar: String = "", @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val callAck: String? = null,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val macros:MacroPublication?=null)
data class Message(val base: Event, val text: String, val edited: Boolean, val deleted: Boolean, val delivered: Boolean, val read: Boolean,
    val reactions: Map<String,String> = emptyMap(),private val localTimelineTime:Long? = null,
    val textEdited:Boolean=edited,val attachmentEdited:Boolean=false) {
    val timelineTime:Long get() = localTimelineTime ?: base.timestamp
}

/** Only the original author may mutate a message. Tombstones always win over late edits. */
fun messages(state:VaultState,chatId:String,self:String):List<Message> =
    messages(state,chatId,self,state.events.filter { it.chatId==chatId })

internal fun messages(state:VaultState,chatId:String,self:String,events:List<Event>):List<Message> {
    val baseMessages=HashMap<String,MutableMap<String,Event>>()
    val ordered=ArrayList<Event>(events.size)
    // Older versions saved later arrival slots. Keep only genuine clock corrections.
    val times=HashMap<String,Long>()
    var sorted=true
    var lastTime=Long.MIN_VALUE
    var lastId=""
    val edits=HashMap<Pair<String,String>,Event>()
    val attachments=HashMap<Pair<String,String>,Event>()
    val textChanges=HashSet<Pair<String,String>>()
    val deleted=HashSet<Pair<String,String>>()
    val cancelled=hashMapOf<Pair<String,String>,MutableSet<Int>>()
    val readIds=HashSet<String>()
    val marks=HashMap<Pair<String,String>,MutableMap<String,Event>>()
    fun newer(event:Event,previous:Event?)=previous==null || event.revision>previous.revision ||
        (event.revision==previous.revision && event.id>previous.id)
    for(event in events) {
        if(event.kind==Kind.MESSAGE && event.id !in state.hiddenMessages) {
            if(baseMessages.getOrPut(event.origin) { HashMap() }.putIfAbsent(event.messageId,event)!=null) continue
            val correction=state.localTimelineTimes[event.id]?.takeIf { it<event.timestamp }
            if(correction!=null) times[event.id]=correction
            val time=correction ?: event.timestamp
            if(time<lastTime || time==lastTime && event.id<lastId) sorted=false
            lastTime=time
            lastId=event.id
            ordered.add(event)
        }
    }
    for(event in events) {
        when(event.kind) {
            Kind.MESSAGE -> Unit
            Kind.EDIT -> {
                if(event.revision<=0) continue
                val key=event.origin to event.messageId
                if(newer(event,edits[key])) edits[key]=event
                if(event.attachment!=null && newer(event,attachments[key])) attachments[key]=event
                val base=baseMessages[event.origin]?.get(event.messageId)
                if(base!=null && event.text!=base.text) textChanges+=key
            }
            Kind.DELETE -> {
                deleted.add(event.origin to event.messageId)
                AlbumCancellation.parse(event.targetAuthor)?.let {
                    cancelled.getOrPut(event.origin to it.album) { hashSetOf() }.add(it.position)
                }
            }
            Kind.READ -> if(event.origin==chatId && event.targetAuthor==self) readIds.add(event.messageId)
            Kind.REACTION -> {
                val actors=marks.getOrPut(event.targetAuthor to event.messageId) { HashMap() }
                if(newer(event,actors[event.origin])) actors[event.origin]=event
            }
            else -> Unit
        }
    }
    val delivered=state.delivered
    fun project(base:Event,slot:Long?):Message {
        val key=base.origin to base.messageId
        val edit=edits[key]
        val replacement=attachments[key]?.attachment
        val removed=cancelled[base.origin to base.albumId]
        val plan=if(removed!=null) base.photoPlan() else null
        val projected=when {
            plan!=null -> base.copy(targetAuthor=plan.without(removed.orEmpty()),attachment=replacement ?: base.attachment)
            replacement!=null -> base.copy(attachment=replacement)
            else -> base
        }
        return Message(projected,edit?.text ?: base.text,edit!=null,key in deleted,
            base.id in delivered || chatId==self,base.origin==self && base.messageId in readIds,
            marks[key]?.mapValues { it.value.reactionSelection() }?.filterValues { it.isNotEmpty() }.orEmpty(),slot,
            textEdited=key in textChanges,attachmentEdited=replacement!=null && replacement!=base.attachment)
    }
    if(!sorted) ordered.sortWith(compareBy<Event> { times[it.id] ?: it.timestamp }.thenBy { it.id })
    if(ordered.size<=3200) return ordered.map { project(it,times[it.id]) }
    return MessagePages(ordered,times,deleted,::project)
}
fun validateEvent(event: Event) {
    event.replyTo?.let { require(validId(it.messageId) && it.author.length <= 128 && it.excerpt.length <= 500 && it.attachmentName.length <= 180 && event.kind == Kind.MESSAGE) }
    require(event.albumId.isEmpty() || (validId(event.albumId) && event.kind == Kind.MESSAGE && event.attachment != null))
    require(validId(event.id) && validId(event.messageId)) { "Некорректный идентификатор" }
    require(event.revision in 0..1_000_000 && event.timestamp > 0) { "Некорректная версия" }
    if(event.kind==Kind.REACTION) require(event.text in reactionChoices || event.text.isEmpty())
    val textLimit=if((event.isGroupWire("roster") || event.isGroupWire("meshMembership")) && event.attachment==null) GROUP_ROSTER_TEXT_LIMIT else 16_000
    require(event.text.length <= textLimit && event.quote.length <= 500) { "Слишком длинное сообщение" }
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
fun readFrame(input: DataInputStream, inspectPrefix:((ByteArray,Int)->Unit)?=null): String {
    val size = input.readInt()
    require(size in 1..MAX_FRAME) { "Недопустимый размер пакета" }
    val bytes=ByteArray(size)
    val prefix=if(inspectPrefix!=null) minOf(size,48*1024) else 0
    if(prefix>0) {
        input.readFully(bytes,0,prefix)
        inspectPrefix?.invoke(bytes,prefix)
    }
    input.readFully(bytes,prefix,size-prefix)
    return bytes.toString(Charsets.UTF_8)
}

internal enum class DeliveryStage(val label:String) {
    QUEUED("в очереди"), PARTIAL("частично"), DIRECT_IN_TRANSIT("через WebRTC"), DISK_IN_TRANSIT("отправляется через Диск"),
    UPLOADED("на Диске"), DELIVERED("доставлено"), READ("прочитано"), LOCAL("локально")
}

internal fun deliveryStage(message:Message,self:String,uploaded:Set<String>,directInTransit:Set<String> = emptySet(),diskInTransit:Set<String> = emptySet()):DeliveryStage = when {
    message.base.chatId==self -> DeliveryStage.LOCAL
    message.read -> DeliveryStage.READ
    message.delivered -> DeliveryStage.DELIVERED
    message.base.id in uploaded -> DeliveryStage.UPLOADED
    message.base.id in diskInTransit -> DeliveryStage.DISK_IN_TRANSIT
    message.base.id in directInTransit -> DeliveryStage.DIRECT_IN_TRANSIT
    else -> DeliveryStage.QUEUED
}

fun deliveryLabel(message:Message,self:String,uploaded:Set<String>,directInTransit:Set<String> = emptySet(),diskInTransit:Set<String> = emptySet())=
    deliveryStage(message,self,uploaded,directInTransit,diskInTransit).label

internal fun slowestDelivery(messages:Sequence<Message>,self:String,uploaded:Set<String>,directInTransit:Set<String> = emptySet(),diskInTransit:Set<String> = emptySet())=
    messages.map { deliveryStage(it,self,uploaded,directInTransit,diskInTransit) }.minOrNull()?.label

internal fun orderedChatKeys(available:List<String>,preferred:List<String>):List<String> {
    val remaining=available.toMutableSet()
    return preferred.filter { remaining.remove(it) } + remaining
}

internal fun unreadChatNavigationOrder(available:List<String>,preferred:List<String>,folders:List<ContactFolder>):List<String> {
    val assigned=folders.flatMapTo(hashSetOf()) { it.members }
    return (orderedChatKeys(available.filterNot { it in assigned },preferred)+folders.flatMap { folder ->
        orderedChatKeys(available.filter { it in folder.members },folder.order+preferred)
    }).distinct()
}

internal fun nextUnreadChat(order:List<String>,offscreen:Set<String>,lastJump:String?):String? {
    val start=lastJump?.let { order.indexOf(it)+1 } ?: 0
    return order.asSequence().drop(start).firstOrNull { it in offscreen }
        ?: order.asSequence().take(start).firstOrNull { it in offscreen }
}
