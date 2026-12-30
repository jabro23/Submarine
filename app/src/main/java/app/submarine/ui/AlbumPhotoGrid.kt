package app.submarine.ui

import kotlin.math.abs
import kotlin.math.roundToInt

internal data class PhotoSlot(val x:Int,val y:Int,val width:Int,val height:Int)

/** Keep the existing bands when later packets extend an album. */
internal class AlbumPhotoGrid {
    private val bands=mutableListOf<List<String>>()

    fun arrange(ids:List<String>,ratios:List<Float>,width:Int,gap:Int):List<PhotoSlot> {
        if(width<=gap+1 || ids.isEmpty()) return emptyList()
        val remaining=ids.toMutableSet()
        val retained=bands.map { band -> band.filter { remaining.remove(it) } }.filter { it.isNotEmpty() }
        bands.clear()
        bands.addAll(retained)
        val added=ids.filter { it in remaining }
        var start=0
        while(start<added.size) {
            val count=if(added.size-start==3) 3 else minOf(2,added.size-start)
            bands.add(added.subList(start,start+count))
            start+=count
        }
        val slots=mutableMapOf<String,PhotoSlot>()
        var top=0
        for(band in bands) {
            val sizes=band.map { ratios[ids.indexOf(it)].coerceIn(.3f,3f) }
            val cells=photoBand(sizes,width,gap)
            band.forEachIndexed { index,id -> slots[id]=cells[index].copy(y=top+cells[index].y) }
            top+=cells.maxOf { it.y+it.height }+gap
        }
        return ids.map { slots.getValue(it) }
    }
}

internal fun plannedPhotoSlots(ratios:List<Int>,positions:List<Int>,width:Int,gap:Int):List<PhotoSlot> {
    val slots=AlbumPhotoGrid().arrange(ratios.indices.map { it.toString() },ratios.map { it/100f },width,gap)
    if(slots.isEmpty()) return emptyList()
    return positions.map { slots[it] } + slots.filterIndexed { index,_ -> index !in positions }
}

internal fun photoBand(ratios:List<Float>,width:Int,gap:Int):List<PhotoSlot> {
    val result=mutableListOf<PhotoSlot>()
    val available=width-gap
    fun pair(a:Float,b:Float):Int {
        val similar=abs(a-b)<=maxOf(a,b)*.08f
        val left=if(similar) available/2 else (available*a/(a+b)).roundToInt().coerceIn(1,available-1)
        val h=(available/(a+b)).roundToInt().coerceAtLeast(1)
        result+=PhotoSlot(0,0,left,h)
        result+=PhotoSlot(left+gap,0,available-left,h)
        return h
    }
    if(ratios.size==3) {
        val tall=ratios.indices.minBy { ratios[it] }
        val other=ratios.indices.filter { it!=tall }
        val a=ratios[other[0]]
        val b=ratios[other[1]]
        val c=ratios[tall]
        if(c<.85f && c<minOf(a,b)*.85f) {
            val left=((available-c*gap)/(1+c*(1/a+1/b))).roundToInt().coerceIn(1,available-1)
            val h1=(left/a).roundToInt().coerceAtLeast(1)
            val h2=(left/b).roundToInt().coerceAtLeast(1)
            val cells=listOf(PhotoSlot(0,0,left,h1),PhotoSlot(0,h1+gap,left,h2),
                PhotoSlot(left+gap,0,available-left,h1+gap+h2))
            return ratios.indices.map { if(it==tall) cells[2] else cells[other.indexOf(it)] }
        }
    }
    val top=if(ratios.size>=2) pair(ratios[0],ratios[1])+gap else 0
    if(ratios.size%2==1) result+=PhotoSlot(0,top,width,(width/ratios.last()).roundToInt().coerceAtLeast(1))
    return result
}
