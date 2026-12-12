package app.submarine.core

import java.util.RandomAccess

/** Logical random access for jumps/search; only recently viewed pages retain rendered objects. */
internal abstract class HistoryPages<T:Any>(final override val size:Int):AbstractList<T>(), RandomAccess {
    private val pages=LinkedHashMap<Int,List<T>>(8,.75f,true)
    protected abstract fun materialize(index:Int):T
    @Synchronized override fun get(index:Int):T {
        if(index !in indices) throw IndexOutOfBoundsException(index.toString())
        val start=index-index%PAGE
        val page=pages.getOrPut(start) {
            if(pages.size>=4) pages.remove(pages.keys.first())
            List(minOf(PAGE,size-start)) { materialize(start+it) }
        }
        return page[index-start]
    }
    internal val residentRows:Int @Synchronized get()=pages.values.sumOf { it.size }
    companion object { const val PAGE=128 }
}

internal class MessagePages(
    val bases:List<Event>,
    private val times:Map<String,Long>,
    val reordered:Boolean,
    private val deleted:Set<Pair<String,String>>,
    private val project:(Event,Long?)->Message
):HistoryPages<Message>(bases.size) {
    override fun materialize(index:Int)=bases[index].let { project(it,times[it.id]) }
    fun time(index:Int)=bases[index].let { times[it.id] ?: it.timestamp }
    fun unread(index:Int,chat:String,seen:Set<String>):Boolean {
        val e=bases[index]
        return e.origin==chat && e.id !in seen && (deleted.isEmpty() || (e.origin to e.messageId) !in deleted)
    }
}

/** Positive slots point to a message (or album head), negative slots to a call. */
internal class TimelinePages private constructor(
    private val source:MessagePages,
    private val rows:IntArray,
    private val albums:Map<Int,List<Int>>,
    private val calls:List<CallLog>
):HistoryPages<ChatTimelineEntry>(rows.size) {
    val keys:List<String> = object:AbstractList<String>(),RandomAccess {
        override val size get()=rows.size
        override fun get(index:Int):String {
            val slot=rows[index]
            return if(slot<0) "call-"+calls[slot.inv()].id else source.bases[slot].id
        }
    }

    override fun materialize(index:Int):ChatTimelineEntry {
        val slot=rows[index]
        if(slot<0) return ChatTimelineEntry(call=calls[slot.inv()])
        return ChatTimelineEntry(messages=albums[slot]?.map { source[it] } ?: listOf(source[slot]))
    }

    fun firstUnread(chat:String,seen:Set<String>):Int = rows.indexOfFirst { slot ->
        slot>=0 && (source.unread(slot,chat,seen) || albums[slot]?.any { source.unread(it,chat,seen) }==true)
    }

    companion object {
        fun create(source:MessagePages,history:List<CallLog>,chat:String):TimelinePages {
            val calls=history.filter { it.peer==chat }.distinctBy { it.id }
            val heads=HashMap<Triple<String,String,Boolean>,Int>()
            val albums=HashMap<Int,MutableList<Int>>()
            val rows=IntArray(source.size+calls.size)
            var count=0
            source.bases.forEachIndexed { index,event ->
                if(event.albumId.isNotEmpty()) {
                    val key=Triple(event.origin,event.albumId,event.forwarded)
                    val head=heads.getOrPut(key) { index }
                    if(head!=index) {
                        albums.getOrPut(head) { mutableListOf(head) }.add(index)
                        return@forEachIndexed
                    }
                }
                rows[count++]=index
            }
            // Base events are sorted by slot and ID, including delayed bursts. Only
            // calls and ties within reordered bursts can require a second ordering.
            fun time(i:Int)=if(i<0) calls[i.inv()].timestamp else source.time(i)
            fun key(i:Int)=if(i<0) "call-"+calls[i.inv()].id else source.bases[i].id
            for(i in calls.indices) rows[count++]=i.inv()
            val order=compareBy<Int> { time(it) }.thenBy { key(it) }
            if(calls.isNotEmpty() || source.reordered) {
                val sorted=Array(count) { rows[it] }
                sorted.sortWith(order)
                for(i in sorted.indices) rows[i]=sorted[i]
            }
            return TimelinePages(source,if(rows.size==count) rows else rows.copyOf(count),albums,calls)
        }
    }
}
