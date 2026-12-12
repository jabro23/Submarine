package app.submarine.core

internal fun chatPreview(text:String,file:Attachment?,incoming:Boolean?=null):String {
    if(radiogramText(text)!=null) return "Радиограмма"
    groupInvitationPreview(text)?.let { return "Приглашение в группу · "+it.title }
    contactCard(text)?.let { return "Контакт · "+it.name }
    if(file==null) return text
    val mime=file.mime.substringBefore(';').trim().lowercase()
    if(mime==app.submarine.net.LINK_PREVIEW_MIME) return text.ifBlank { "Ссылка" }
    val kind=when {
        file.isVideoCircle -> "Видеокружок"
        file.isGif -> "GIF-анимация"
        mime=="audio/x-submarine-voice" -> "Голосовое сообщение"
        mime.startsWith("video/") -> "Видео"
        mime.startsWith("image/") -> "Фото"
        mime.startsWith("audio/") -> "Аудио"
        mime.isEmpty() || mime=="application/octet-stream" -> when(file.name.substringAfterLast('.',"").lowercase()) {
            "mp4","mkv","webm","mov","avi","3gp","m4v" -> "Видео"
            "jpg","jpeg","png","webp","heic","heif","avif" -> "Фото"
            "mp3","m4a","aac","flac","ogg","wav","opus" -> "Аудио"
            else -> "Документ"
        }
        else -> "Документ"
    }
    val caption=text.trim()
    val label=when(incoming) { true -> "Получено · $kind"; false -> "Отправлено · $kind"; null -> kind }
    return if(caption.isEmpty() || caption==file.name) label else "$label · $caption"
}

/** Stable message/album keys keep scrolling and selection independent of call entries. */
data class ChatTimelineEntry(val messages: List<Message> = emptyList(),val call: CallLog? = null) {
    val key: String get() = call?.let { "call-${it.id}" } ?: messages.first().base.id
    val timestamp: Long get() = call?.timestamp ?: messages.first().base.timestamp
    val orderTime: Long get() = call?.timestamp ?: messages.first().timelineTime
}

/** A true entry shares its upper edge with the preceding item. Calls have no author here. */
internal inline fun <T> minuteJoins(items:List<T>,author:(T)->String?,time:(T)->Long,
    forwarded:(T)->Boolean={false},width:(T)->Int={1}):BooleanArray {
    val joins=BooleanArray(items.size)
    var previous:String?=null
    var previousForwarded=false
    var first=0L
    var narrow=0
    var wide=0
    for((index,item) in items.withIndex()) {
        val sender=author(item)
        val isForwarded=forwarded(item)
        val stamp=time(item)
        val measured=width(item)
        val minWidth=minOf(narrow,measured)
        val maxWidth=maxOf(wide,measured)
        joins[index]=sender!=null && sender==previous && isForwarded==previousForwarded && stamp>=first &&
            stamp/60_000L==first/60_000L && minWidth>0 && minWidth*3L>=maxWidth*2L
        if(joins[index]) { narrow=minWidth; wide=maxWidth }
        else { first=stamp; narrow=measured; wide=measured }
        previous=sender
        previousForwarded=isForwarded
    }
    return joins
}

internal fun BooleanArray.minuteRanges():Array<IntRange?> {
    val ranges=arrayOfNulls<IntRange>(size)
    var start=0
    while(start<size) {
        var end=start
        while(end<lastIndex && this[end+1]) end++
        if(end>start) {
            val run=start..end
            for(index in run) ranges[index]=run
        }
        start=end+1
    }
    return ranges
}
fun chatTimeline(messages: List<Message>,calls: List<CallLog>,chat: String): List<ChatTimelineEntry> =
    if(messages is MessagePages) TimelinePages.create(messages,calls,chat) else (messageGroups(messages).map { ChatTimelineEntry(messages = it) } + calls.filter { it.peer == chat }.distinctBy { it.id }.map { ChatTimelineEntry(call = it) })
        .sortedWith(compareBy<ChatTimelineEntry> { it.orderTime }.thenBy { it.key })
internal fun VaultState.nextMessageTime(chat: String, now: Long = System.currentTimeMillis()): Long {
    // Tolerate ordinary clock skew without letting a broken peer clock advance other chats.
    if(events is EventLog && localTimelineTimes.isEmpty()) {
        val max=events.maximum(chat)
        if(max<=now+300_000) return maxOf(now,max+1)
    }
    val latest = events.asSequence().filter { it.chatId == chat && it.kind == Kind.MESSAGE }
        .map { localTimelineTimes[it.id] ?: it.timestamp }
        .filter { it <= now + 300_000 }.maxOrNull() ?: 0L
    return maxOf(now, latest + 1)
}

internal fun VaultState.placeIncomingMessage(event:Event,receivedAt:Long):VaultState {
    val orderTime=nextMessageTime(event.chatId,receivedAt)
    if(event.timestamp in orderTime..(receivedAt+300_000)) return this
    return copy(localTimelineTimes=localTimelineTimes+(event.id to orderTime))
}

/** Preserve local timeline slots while restoring the sender's order within a delivery burst. */
internal fun orderDelayedIncoming(messages:List<Message>,chat:String,self:String,calls:List<CallLog>):List<Message> =
    orderIncoming(messages,chat,self,calls,{ it.base },{ it.timelineTime }) { message,time -> message.copy(localTimelineTime=time) }

internal fun <T> orderIncoming(messages:List<T>,chat:String,self:String,calls:List<CallLog>,
    base:(T)->Event, time:(T)->Long, place:(T,Long)->T):List<T> {
    if(chat==self || messages.size<2) return messages
    val callTimes=calls.asSequence().filter { it.peer==chat }.map { it.timestamp }.sorted().toList()
    fun delayed(message:T)=base(message).origin==chat && time(message)>base(message).timestamp
    var changed:MutableList<T>?=null
    var callIndex=0
    var start=0
    while(start<messages.lastIndex) {
        val first=messages[start]
        if(!delayed(first)) {
            start++
            continue
        }
        while(callIndex<callTimes.size && callTimes[callIndex]<=time(first)) callIndex++
        val nextCall=callTimes.getOrElse(callIndex) { Long.MAX_VALUE }
        var end=start+1
        var needsReorder=false
        while(end<messages.size) {
            val previous=messages[end-1]
            val next=messages[end]
            if(!delayed(next) || time(next)>=nextCall || time(next)-time(previous)>120_000L) break
            if(base(next).timestamp<base(previous).timestamp) needsReorder=true
            end++
        }
        if(needsReorder) {
            val result=changed ?: messages.toMutableList().also { changed=it }
            val sorted=messages.subList(start,end).sortedBy { base(it).timestamp }
            sorted.forEachIndexed { index,message ->
                val slot=start+index
                result[slot]=place(message,time(messages[slot]))
            }
        }
        start=end
    }
    return changed ?: messages
}

fun callDuration(seconds: Long): String {
    val value = seconds.coerceAtLeast(0)
    return if(value >= 3600) "%d:%02d:%02d".format(java.util.Locale.ROOT,value/3600,value/60%60,value%60)
        else "%d:%02d".format(java.util.Locale.ROOT,value/60,value%60)
}
fun callDescription(call: CallLog): String {
    val direction = if(call.incoming) "Входящий" else "Исходящий"
    if(call.connected) return "$direction звонок · ${callDuration(call.durationSeconds)}"
    return when(call.result) {
        "Пропущенный входящий вызов", "Пропущен: другой звонок" -> "$direction звонок · пропущен"
        "Входящий вызов отклонён" -> "Входящий · отклонён"
        "Исходящий вызов отменён" -> "Исходящий · отменён"
        "Нет ответа или недоступен канал связи" -> "$direction звонок · нет ответа"
        "Собеседник занят" -> "$direction звонок · занято"
        "Собеседник завершил вызов" -> "$direction звонок · завершён собеседником"
        else -> "$direction звонок · соединение прервано"
    }
}
