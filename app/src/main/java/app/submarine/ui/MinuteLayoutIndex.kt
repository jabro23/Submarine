package app.submarine.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.structuralEqualityPolicy
import app.submarine.core.minuteJoins
import app.submarine.core.minuteRanges

/** Reading one measured row subscribes only to changes in that row's width. */
internal class BubbleWidths {
    private val cells=HashMap<String,MutableIntState>()
    private fun cell(key:String)=cells.getOrPut(key) { mutableIntStateOf(0) }
    operator fun get(key:String):Int?=cell(key).intValue.takeIf { it>0 }
    operator fun set(key:String,width:Int) { cell(key).intValue=width }
    operator fun contains(key:String)=get(key)!=null
}

internal class ChatMeasurements {
    val natural=BubbleWidths()
    val displayed=BubbleWidths()
    private val minutes=object:android.util.LruCache<List<MinuteRow>,State<List<MessageRun?>>>(2048) {
        override fun sizeOf(key:List<MinuteRow>,value:State<List<MessageRun?>>)=key.size
    }

    fun minute(rows:List<MinuteRow>):State<List<MessageRun?>> {
        minutes.get(rows)?.let { return it }
        val ranges=minuteJoins(rows,{ it.author },{ it.time },{ it.forwarded },{ it.groupingWidth }).minuteRanges()
        return derivedStateOf(structuralEqualityPolicy()) {
            val widths=HashMap<IntRange,Int>()
            ranges.map { run ->
                run?.let { range ->
                    MessageRun(range,widths.getOrPut(range) { range.maxOf { index -> natural[rows[index].key] ?: 0 } })
                }
            }
        }.also { minutes.put(rows,it) }
    }
}

internal data class MinuteRow(val key:String,val author:String?,val time:Long,val forwarded:Boolean,val groupingWidth:Int=1)

/** Classify before the first layout. Actual measurements align edges, never toggle a clock. */
internal class GroupingWidth(fontScale:Float) {
    private val paint=android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { textSize=16f*fontScale }

    fun of(text:String,media:Boolean):Int {
        var width=if(media) 240 else 64
        var start=0
        while(start<text.length && width<290) {
            val newline=text.indexOf('\n',start)
            val end=if(newline<0) text.length else newline
            width=maxOf(width,20+paint.measureText(text,start,minOf(end,start+96)).toInt())
            start=end+1
        }
        return width.coerceAtMost(290)
    }
}
internal data class MessageRun(val rows:IntRange,val width:Int)

private data class MeasurementKey(val profile:String,val chat:String,val width:Int,val density:Float,
    val fontScale:Float,val typography:androidx.compose.material3.Typography,val deliveryMode:String,val eachTime:Boolean)
private val recentMeasurements=android.util.LruCache<MeasurementKey,ChatMeasurements>(8)

@androidx.compose.runtime.Composable
internal fun rememberChatMeasurements(profile:String,chat:String,deliveryMode:String,eachTime:Boolean):ChatMeasurements {
    val density=androidx.compose.ui.platform.LocalDensity.current
    val key=MeasurementKey(profile,chat,androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp,
        density.density,density.fontScale,androidx.compose.material3.MaterialTheme.typography,deliveryMode,eachTime)
    return androidx.compose.runtime.remember(key) {
        recentMeasurements.get(key) ?: ChatMeasurements().also { recentMeasurements.put(key,it) }
    }
}

/** A merge never crosses a minute boundary. Group only minutes requested by the lazy list. */
internal class MinuteLayoutIndex<T>(private val rows:List<T>,private val measurements:ChatMeasurements,
    private val key:(T)->String,private val author:(T)->String?,private val time:(T)->Long,
    private val forwarded:(T)->Boolean,private val groupingWidth:(T)->Int) {
    private val starts=IntArray(rows.size)
    private val cached=HashMap<Int,State<List<MessageRun?>>>()
    init {
        var start=0
        for(i in rows.indices) {
            if(i>0 && time(rows[i])/60_000!=time(rows[i-1])/60_000) start=i
            starts[i]=start
        }
    }
    operator fun get(index:Int):MessageRun? {
        val start=starts.getOrNull(index) ?: return null
        val ranges=cached.getOrPut(start) {
            var end=start+1
            while(end<rows.size && starts[end]==start) end++
            measurements.minute(rows.subList(start,end).map { MinuteRow(key(it),author(it),time(it),forwarded(it),groupingWidth(it)) })
        }
        val run=ranges.value[index-start] ?: return null
        return if(start==0) run else run.copy(rows=(start+run.rows.first)..(start+run.rows.last))
    }
}
