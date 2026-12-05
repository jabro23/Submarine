package app.submarine.ui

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
}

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
internal class MinuteLayoutIndex<T>(private val rows:List<T>,private val author:(T)->String?,
    private val time:(T)->Long,private val forwarded:(T)->Boolean,private val width:(T)->Int) {
    private val starts=IntArray(rows.size)
    private val cached=HashMap<Int,State<List<IntRange?>>>()
    init {
        var start=0
        for(i in rows.indices) {
            if(i>0 && time(rows[i])/60_000!=time(rows[i-1])/60_000) start=i
            starts[i]=start
        }
    }
    operator fun get(index:Int):IntRange? {
        val start=starts.getOrNull(index) ?: return null
        val ranges=cached.getOrPut(start) {
            var end=start+1
            while(end<rows.size && starts[end]==start) end++
            val minute=rows.subList(start,end)
            derivedStateOf(structuralEqualityPolicy()) {
                val local=minuteJoins(minute,author,time,forwarded,width).minuteRanges()
                var indexInMinute=0
                while(indexInMinute<local.size) {
                    val run=local[indexInMinute]
                    if(run==null) indexInMinute++ else {
                        val absolute=(start+run.first)..(start+run.last)
                        for(j in run) local[j]=absolute
                        indexInMinute=run.last+1
                    }
                }
                local.asList()
            }
        }
        return ranges.value[index-start]
    }
}
