package app.submarine.core

/** Stable message/album keys keep scrolling and selection independent of call entries. */
data class ChatTimelineEntry(val messages: List<Message> = emptyList(),val call: CallLog? = null) {
    val key: String get() = call?.let { "call-${it.id}" } ?: messages.first().base.id
    val timestamp: Long get() = call?.timestamp ?: messages.first().base.timestamp
}

/** A true entry shares its upper edge with the preceding item. Calls have no author here. */
internal inline fun <T> minuteJoins(items:List<T>,author:(T)->String?,time:(T)->Long,width:(T)->Int={1},forwarded:(T)->Boolean={false}):BooleanArray {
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
        val w=width(item)
        val minWidth=minOf(narrow,w)
        val maxWidth=maxOf(wide,w)
        joins[index]=sender!=null && sender==previous && isForwarded==previousForwarded && stamp>=first && stamp/60_000L==first/60_000L &&
            minWidth>0 && minWidth.toLong()*100>=maxWidth.toLong()*85
        if(joins[index]) { narrow=minWidth; wide=maxWidth }
        else { first=stamp; narrow=w; wide=w }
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
    (messageGroups(messages).map { ChatTimelineEntry(messages = it) } + calls.filter { it.peer == chat }.distinctBy { it.id }.map { ChatTimelineEntry(call = it) })
        .sortedWith(compareBy<ChatTimelineEntry> { it.timestamp }.thenBy { it.key })
fun callDuration(seconds: Long): String {
    val value = seconds.coerceAtLeast(0)
    return if(value >= 3600) "%d:%02d:%02d".format(java.util.Locale.ROOT,value/3600,value/60%60,value%60)
        else "%d:%02d".format(java.util.Locale.ROOT,value/60,value%60)
}
fun callDescription(call: CallLog): String = (if(call.incoming) "Входящий звонок" else "Исходящий звонок") + " · " +
    if(call.connected) callDuration(call.durationSeconds) else call.result
