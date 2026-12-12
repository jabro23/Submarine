package app.submarine.core

import java.lang.ref.WeakReference
import java.util.RandomAccess

/** Immutable prefix shared between snapshots. A bounded tail avoids copying the
 * entire transcript on every send. Removing/replacing events drops the index. */
internal class EventLog private constructor(
    private val prefix:Prefix,
    private val tail:List<Event>,
    private val parent:WeakReference<List<Event>>?
):AbstractList<Event>(),RandomAccess {
    private class Prefix(val events:List<Event>) {
        private val slots=IntArray(Integer.highestOneBit(events.size)*4)
        private val latest=HashMap<String,Long>()
        private fun slot(id:String):Int {
            val mask=slots.size-1
            val hash=id.hashCode()
            var i=(hash xor (hash ushr 16)) and mask
            while(slots[i]!=0 && events[slots[i]-1].id!=id) i=(i+1) and mask
            return i
        }
        init {
            events.forEachIndexed { index,e ->
                val position=slot(e.id)
                if(slots[position]==0) slots[position]=index+1
                if(e.kind==Kind.MESSAGE && e.timestamp>(latest[e.chatId] ?: 0L)) latest[e.chatId]=e.timestamp
            }
        }
        fun find(id:String)=events.getOrNull(slots[slot(id)]-1)
        fun maximum(chat:String)=latest[chat] ?: 0L
    }

    override val size=prefix.events.size+tail.size
    override fun get(index:Int)=if(index<prefix.events.size) prefix.events[index] else tail[index-prefix.events.size]
    fun extends(previous:List<*>)=parent?.get()===previous
    fun findId(id:String)=prefix.find(id) ?: tail.firstOrNull { it.id==id }
    fun maximum(chat:String):Long {
        var time=prefix.maximum(chat)
        for(e in tail) if(e.chatId==chat && e.kind==Kind.MESSAGE) time=maxOf(time,e.timestamp)
        return time
    }
    fun append(new:List<Event>):EventLog {
        val link=WeakReference<List<Event>>(this)
        return if(tail.size+new.size<=1024) EventLog(prefix,tail+new,link)
            else EventLog(Prefix(this+new),emptyList(),link)
    }
    companion object {
        fun indexed(events:List<Event>):List<Event> =
            if(events is EventLog || events.size<2048) events else EventLog(Prefix(events),emptyList(),null)
    }
}

internal fun List<Event>.withEvents(added:List<Event>):List<Event> =
    if(this is EventLog) append(added) else EventLog.indexed(this+added)
internal fun List<Event>.eventById(id:String):Event? =
    if(this is EventLog) findId(id) else firstOrNull { it.id==id }
