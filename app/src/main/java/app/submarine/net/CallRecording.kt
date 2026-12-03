package app.submarine.net

import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.os.Environment
import android.provider.MediaStore
import org.webrtc.audio.JavaAudioDeviceModule.AudioSamples
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** PCM WAV: local voice on the left, remote voice on the right. */
internal class CallRecording(private val context: Context, private val finished: (Boolean)->Unit) {
    private val running = AtomicBoolean(true)
    private val local = ArrayBlockingQueue<ByteArray>(64)
    private val remote = ArrayBlockingQueue<ByteArray>(64)
    private val rate = 16000

    fun append(samples: AudioSamples, microphone: Boolean) {
        if(!running.get() || samples.audioFormat != AudioFormat.ENCODING_PCM_16BIT) return
        val channels=samples.channelCount
        if(channels<1 || samples.sampleRate<1) return
        val frames=samples.data.size/(2*channels)
        val output=ByteArray((frames.toLong()*rate/samples.sampleRate).toInt()*2)
        for(i in 0 until output.size/2) {
            val pos=(i.toLong()*samples.sampleRate/rate).toInt()*channels*2
            output[2*i]=samples.data[pos]; output[2*i+1]=samples.data[pos+1]
        }
        if(output.isNotEmpty()) (if(microphone) local else remote).offer(output)
    }

    fun stop() { running.set(false) }
    fun start() { thread(name="Submarine WAV") { writeRecording() } }

    private fun header(bytes:Int): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(bytes+36); put("WAVEfmt ".toByteArray()); putInt(16)
        putShort(1); putShort(2); putInt(rate); putInt(rate*4); putShort(4); putShort(16)
        put("data".toByteArray()); putInt(bytes)
    }.array()

    private class Reader(val queue:ArrayBlockingQueue<ByteArray>) {
        var chunk=ByteArray(0); var index=0
        fun next():Short {
            if(index>=chunk.size) { chunk=queue.poll() ?: return 0; index=0 }
            val value=(chunk[index].toInt() and 255) or (chunk[index+1].toInt() shl 8)
            index+=2; return value.toShort()
        }
        fun hasData()=index<chunk.size || queue.isNotEmpty()
    }

    private fun writeRecording() {
        val resolver=context.contentResolver
        var uri:android.net.Uri?=null
        val success=runCatching {
            val values=ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME,"Submarine-"+System.currentTimeMillis()+".wav")
                put(MediaStore.Audio.Media.MIME_TYPE,"audio/wav")
                put(MediaStore.Audio.Media.RELATIVE_PATH,Environment.DIRECTORY_MUSIC+"/Submarine")
                put(MediaStore.Audio.Media.IS_PENDING,1)
            }
            val entry=checkNotNull(resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,values))
            uri=entry
            val left=Reader(local); val right=Reader(remote)
            var bytes=0
            android.os.ParcelFileDescriptor.AutoCloseOutputStream(checkNotNull(resolver.openFileDescriptor(entry,"rw"))).use { file ->
                file.write(header(0))
                val block=ByteBuffer.allocate(rate/50*4).order(ByteOrder.LITTLE_ENDIAN)
                var next=android.os.SystemClock.elapsedRealtime()+60
                while((running.get() || left.hasData() || right.hasData()) && bytes<Int.MAX_VALUE-4096) {
                    val wait=next-android.os.SystemClock.elapsedRealtime()
                    if(wait>0 && running.get()) Thread.sleep(wait)
                    next+=20
                    block.clear()
                    repeat(rate/50) { block.putShort(left.next()); block.putShort(right.next()) }
                    file.write(block.array()); bytes+=block.capacity()
                }
                file.channel.position(0); file.write(header(bytes))
            }
            check(resolver.update(entry,ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING,0) },null,null)>0)
        }.isSuccess
        running.set(false)
        if(!success) uri?.let { runCatching { resolver.delete(it,null,null) } }
        finished(success)
    }
}
