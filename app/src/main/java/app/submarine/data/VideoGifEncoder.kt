package app.submarine.data

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.PriorityQueue

/** GIF89a writer with a palette adapted to each frame and LZW compression. */
internal class VideoGifEncoder(
    private val width:Int,private val height:Int,private val colorBits:Int,private val output:OutputStream
) {
    private val palette=AdaptiveGifPalette(1 shl colorBits)
    init {
        require(width in 1..640 && height in 1..640 && colorBits in 6..8)
        output.write("GIF89a".toByteArray(Charsets.US_ASCII))
        word(width); word(height)
        // Each image has its own color table, so its colors follow the source frame.
        output.write(0x70)
        output.write(0); output.write(0)
        output.write(byteArrayOf(0x21,0xff.toByte(),11))
        output.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        output.write(byteArrayOf(3,1,0,0,0))
    }

    private fun word(value:Int) { output.write(value and 255); output.write(value shr 8) }

    fun frame(pixels:IntArray,delayCentiseconds:Int) {
        require(pixels.size==width*height && delayCentiseconds in 1..65535)
        val colors=palette.build(pixels)
        output.write(byteArrayOf(0x21,0xf9.toByte(),4,4))
        word(delayCentiseconds); output.write(0); output.write(0)
        output.write(0x2c)
        word(0); word(0); word(width); word(height); output.write(0x80 or (colorBits-1))
        for(color in colors) {
            output.write((color ushr 16) and 255)
            output.write((color ushr 8) and 255)
            output.write(color and 255)
        }
        val clear=1 shl colorBits
        val end=clear+1
        var next=end+1
        var bits=colorBits+1
        output.write(colorBits)
        val compressed=ByteArrayOutputStream()
        var bitBuffer=0
        var bitCount=0
        fun emit(code:Int) {
            bitBuffer=bitBuffer or (code shl bitCount)
            bitCount+=bits
            while(bitCount>=8) {
                compressed.write(bitBuffer and 255)
                bitBuffer=bitBuffer ushr 8
                bitCount-=8
            }
            if(next>=(1 shl bits) && bits<12) bits++
        }
        val dictionary=HashMap<Int,Int>(4096)
        emit(clear)
        var prefix=palette.index(pixels[0])
        for(index in 1 until pixels.size) {
            val suffix=palette.index(pixels[index])
            val combination=(prefix shl 8) or suffix
            val code=dictionary[combination]
            if(code!=null) prefix=code
            else {
                emit(prefix)
                if(next<4096) dictionary[combination]=next++
                else {
                    emit(clear)
                    dictionary.clear()
                    next=end+1
                    bits=colorBits+1
                }
                prefix=suffix
            }
        }
        emit(prefix); emit(end)
        if(bitCount>0) compressed.write(bitBuffer and 255)
        val bytes=compressed.toByteArray()
        var position=0
        while(position<bytes.size) {
            val count=minOf(255,bytes.size-position)
            output.write(count); output.write(bytes,position,count)
            position+=count
        }
        output.write(0)
    }

    fun finish() { output.write(0x3b) }
}

/** Population-weighted median cut over an RGB histogram. Full eight-bit averages
 * preserve the brightness and hue of the source rather than stretching each channel. */
private class AdaptiveGifPalette(private val capacity:Int) {
    private val counts=IntArray(1 shl 18)
    private val red=IntArray(counts.size)
    private val green=IntArray(counts.size)
    private val blue=IntArray(counts.size)
    private val bins=IntArray(counts.size)
    private val scratch=IntArray(counts.size)
    private val indices=IntArray(counts.size)
    private var used=0

    private data class Box(val start:Int,val end:Int,val population:Int,val axis:Int,val score:Long)
    private fun key(pixel:Int)=((pixel ushr 18 and 63) shl 12) or
        ((pixel ushr 10 and 63) shl 6) or (pixel ushr 2 and 63)
    fun index(pixel:Int)=indices[key(pixel)]

    fun build(pixels:IntArray):IntArray {
        for(i in 0 until used) {
            val bin=bins[i]
            counts[bin]=0; red[bin]=0; green[bin]=0; blue[bin]=0
        }
        used=0
        for(pixel in pixels) {
            val bin=key(pixel)
            if(counts[bin]++==0) bins[used++]=bin
            red[bin]+=pixel ushr 16 and 255
            green[bin]+=pixel ushr 8 and 255
            blue[bin]+=pixel and 255
        }
        val queue=PriorityQueue<Box>(compareByDescending<Box> { it.score }.thenBy { it.start })
        queue.add(box(0,used))
        while(queue.size<capacity && (queue.peek()?.score ?: 0L)>0L) {
            val current=queue.remove()
            val middle=split(current)
            queue.add(box(current.start,middle))
            queue.add(box(middle,current.end))
        }
        val colors=IntArray(capacity)
        var index=0
        for(current in queue) {
            var r=0L; var g=0L; var b=0L
            for(i in current.start until current.end) {
                val bin=bins[i]
                r+=red[bin]; g+=green[bin]; b+=blue[bin]
                indices[bin]=index
            }
            val n=current.population
            colors[index++]=(((r+n/2)/n).toInt() shl 16) or
                (((g+n/2)/n).toInt() shl 8) or ((b+n/2)/n).toInt()
        }
        return colors
    }

    private fun box(start:Int,end:Int):Box {
        var minR=63; var minG=63; var minB=63
        var maxR=0; var maxG=0; var maxB=0
        var population=0
        for(i in start until end) {
            val bin=bins[i]
            val r=bin ushr 12; val g=bin ushr 6 and 63; val b=bin and 63
            minR=minOf(minR,r); maxR=maxOf(maxR,r)
            minG=minOf(minG,g); maxG=maxOf(maxG,g)
            minB=minOf(minB,b); maxB=maxOf(maxB,b)
            population+=counts[bin]
        }
        val r=maxR-minR; val g=maxG-minG; val b=maxB-minB
        val axis=when { g>=r && g>=b -> 6; r>=b -> 12; else -> 0 }
        val span=maxOf(r,g,b)
        return Box(start,end,population,axis,population.toLong()*span*span)
    }

    private fun split(box:Box):Int {
        val offsets=IntArray(64)
        for(i in box.start until box.end) offsets[bins[i] ushr box.axis and 63]++
        var offset=box.start
        for(i in offsets.indices) {
            val count=offsets[i]
            offsets[i]=offset
            offset+=count
        }
        for(i in box.start until box.end) {
            val bin=bins[i]
            scratch[offsets[bin ushr box.axis and 63]++]=bin
        }
        scratch.copyInto(bins,box.start,box.start,box.end)
        var half=0
        var middle=box.start
        while(middle<box.end-1 && half*2<box.population) half+=counts[bins[middle++]]
        return middle.coerceIn(box.start+1,box.end-1)
    }
}
