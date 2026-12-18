package app.submarine.data

import java.io.ByteArrayOutputStream
import java.io.OutputStream

/** Small GIF89a writer with a fixed RGB palette and per-frame LZW compression. */
internal class VideoGifEncoder(
    private val width:Int,private val height:Int,private val colorBits:Int,private val output:OutputStream
) {
    private val redBits=if(colorBits>=7) 3 else 2
    private val greenBits=if(colorBits==8) 3 else 2
    private val blueBits=2
    init {
        require(width in 1..640 && height in 1..640 && colorBits in 6..8)
        output.write("GIF89a".toByteArray(Charsets.US_ASCII))
        word(width); word(height)
        output.write(0x80 or 0x70 or (colorBits-1))
        output.write(0); output.write(0)
        for(index in 0 until (1 shl colorBits)) {
            output.write(component(index shr (greenBits+blueBits),redBits))
            output.write(component(index shr blueBits,greenBits))
            output.write(component(index,blueBits))
        }
        // Repeat indefinitely.
        output.write(byteArrayOf(0x21,0xff.toByte(),11))
        output.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        output.write(byteArrayOf(3,1,0,0,0))
    }

    private fun component(value:Int,bits:Int):Int {
        val maximum=(1 shl bits)-1
        return (value and maximum)*255/maximum
    }
    private fun word(value:Int) { output.write(value and 255); output.write(value shr 8) }

    fun frame(pixels:IntArray,delayCentiseconds:Int) {
        require(pixels.size==width*height && delayCentiseconds in 1..65535)
        output.write(byteArrayOf(0x21,0xf9.toByte(),4,4))
        word(delayCentiseconds); output.write(0); output.write(0)
        output.write(0x2c)
        word(0); word(0); word(width); word(height); output.write(0)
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
        fun palette(pixel:Int):Int =
            (((pixel ushr (24-redBits)) and ((1 shl redBits)-1)) shl (greenBits+blueBits)) or
                (((pixel ushr (16-greenBits)) and ((1 shl greenBits)-1)) shl blueBits) or
                ((pixel ushr (8-blueBits)) and ((1 shl blueBits)-1))
        val dictionary=HashMap<Int,Int>(4096)
        emit(clear)
        var prefix=palette(pixels[0])
        for(index in 1 until pixels.size) {
            val suffix=palette(pixels[index])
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
