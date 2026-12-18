package app.submarine.data

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random

class VideoGifEncoderTest {
    @Test fun readableFramesAndTimingAcrossPaletteSizes() {
        // Android's local test compiler uses the Android boot classpath.
        // At runtime the host JDK supplies an independent GIF decoder.
        val imageIo=Class.forName("javax.imageio.ImageIO")
        val readerClass=Class.forName("javax.imageio.ImageReader")
        val imageClass=Class.forName("java.awt.image.BufferedImage")
        for(bits in 6..8) {
            val width=128
            val height=96
            val output=ByteArrayOutputStream()
            val encoder=VideoGifEncoder(width,height,bits,output)
            val random=Random(311)
            val first=IntArray(width*height) { random.nextInt() or 0xff000000.toInt() }
            val second=IntArray(width*height) { 0xff00ff00.toInt() }
            val subtle=IntArray(width*height) { index ->
                val shade=index%32*3
                0xff000000.toInt() or ((83+shade) shl 16) or ((102+shade) shl 8) or (120+shade)
            }
            encoder.frame(first,8);encoder.frame(second,9);encoder.frame(subtle,8);encoder.finish()
            val readers=imageIo.getMethod("getImageReadersByFormatName",String::class.java).invoke(null,"gif") as Iterator<*>
            val reader=readers.next()
            val input=imageIo.getMethod("createImageInputStream",Any::class.java).invoke(null,ByteArrayInputStream(output.toByteArray())) as AutoCloseable
            try {
                readerClass.getMethod("setInput",Any::class.java).invoke(reader,input)
                assertEquals(3,readerClass.getMethod("getNumImages",Boolean::class.javaPrimitiveType).invoke(reader,true))
                val read=readerClass.getMethod("read",Int::class.javaPrimitiveType)
                val image=read.invoke(reader,0)
                val rgb=imageClass.getMethod("getRGB",Int::class.javaPrimitiveType,Int::class.javaPrimitiveType)
                assertEquals(width,imageClass.getMethod("getWidth").invoke(image))
                assertEquals(height,imageClass.getMethod("getHeight").invoke(image))
                for(index in first.indices step 41) {
                    val decoded=rgb.invoke(image,index%width,index/width) as Int
                    for(shift in listOf(0,8,16))
                        assertTrue(kotlin.math.abs(((first[index] ushr shift) and 255)-((decoded ushr shift) and 255))<=85)
                }
                assertEquals(0xff00ff00.toInt(),rgb.invoke(read.invoke(reader,1),5,5))
                val decodedSubtle=read.invoke(reader,2)
                for(index in 0 until 32) {
                    val decoded=rgb.invoke(decodedSubtle,index,0) as Int
                    for(shift in listOf(0,8,16))
                        assertTrue("Subtle colors must not be stretched to the extremes",
                            kotlin.math.abs(((subtle[index] ushr shift) and 255)-((decoded ushr shift) and 255))<=3)
                }
                val metadata=readerClass.getMethod("getImageMetadata",Int::class.javaPrimitiveType).invoke(reader,1)
                val node=Class.forName("javax.imageio.metadata.IIOMetadata").getMethod("getAsTree",String::class.java)
                    .invoke(metadata,"javax_imageio_gif_image_1.0") as org.w3c.dom.Node
                val control=(0 until node.childNodes.length).map { node.childNodes.item(it) }.first { it.nodeName=="GraphicControlExtension" }
                assertEquals("9",control.attributes.getNamedItem("delayTime").nodeValue)
            } finally { readerClass.getMethod("dispose").invoke(reader);input.close() }
        }
    }
}
