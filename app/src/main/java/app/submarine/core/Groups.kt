@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
package app.submarine.core

import kotlinx.serialization.Serializable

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

internal fun String?.reactionSet():Set<String> =
    if(isNullOrEmpty()) emptySet() else split(' ').filterTo(linkedSetOf()) { it in reactionChoices }

internal fun toggleReaction(current:String?,emoji:String):String {
    val selected=current.reactionSet()
    return (if(emoji in selected) selected-emoji else selected+emoji).joinToString(" ")
}

// Older clients display the last selected emoji. Updated clients read the full selection.
internal fun Event.reactionSelection():String = if(quote.isEmpty()) text else quote.reactionSet().joinToString(" ")

@Serializable data class GroupLine(val id:String,val author:String,val name:String,val text:String,val time:Long,@kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val attachment:Attachment?=null)
@Serializable data class GroupLineChange(val version:Long,val text:String? = null)
@Serializable data class SubGroup(val id:String,val admin:String,val title:String,val members:Set<String>,val pending:Set<String> = emptySet(),val invited:Boolean=false,val closed:Boolean=false,val version:Long=0,val lines:List<GroupLine> = emptyList(),val reactions:Map<String,Map<String,String>> = emptyMap(),val reactionVersions:Map<String,Long> = emptyMap(),val status:String="",val statusVersion:Long=0,val wallpaper:Attachment?=null,val wallpaperVersion:Long=0,val lineChanges:Map<String,GroupLineChange> = emptyMap(), val forwardedLines:Set<String> = emptySet(),val hiddenLines:Set<String> = emptySet(),val replies:Map<String,ReplyReference> = emptyMap(),val pendingLineIds:Set<String> = emptySet(),val pins:Map<String,PinMark> = emptyMap())
@Serializable data class GroupWire(val op:String,val group:String,val value:String="",val line:GroupLine?=null,val members:Set<String> = emptySet(),val version:Long=0,val author:String="")

fun GroupLine.asMessage(group:SubGroup) = Message(Event(id=id,messageId=id,chatId=group.id,origin=if(id in group.pendingLineIds) author else group.admin,timestamp=time,text=text,attachment=attachment),text,false,false,true,false)
