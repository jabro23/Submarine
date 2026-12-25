package app.submarine.data

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import android.media.MediaDataSource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*
import kotlinx.coroutines.*

internal class AudioBytes(private val bytes:ByteArray):MediaDataSource() {
    override fun getSize()=bytes.size.toLong()
    override fun close() {}
    override fun readAt(position:Long,buffer:ByteArray,offset:Int,size:Int):Int {
        if(size==0) return 0
        if(position !in 0L until bytes.size.toLong()) return -1
        val count=minOf(size,bytes.size-position.toInt())
        bytes.copyInto(buffer,offset,position.toInt(),position.toInt()+count)
        return count
    }
}

internal class VideoAudioEnvelope(private val durationUs:Long,private val levels:FloatArray) {
    fun levelAt(positionMs:Int):Float {
        val positionUs=positionMs.toLong()*1000
        if(positionUs !in 0 until durationUs) return 0f
        return levels[(positionUs*levels.size/durationUs).toInt().coerceIn(levels.indices)]
    }
}

internal class VoiceWaveform(val durationMs:Int) {
    val levels=FloatArray(COLUMNS)
    fun pack():ByteArray=ByteBuffer.allocate(PACKED).apply {
        putInt(durationMs)
        levels.forEach {put((it.coerceIn(0f,1f)*255).roundToInt().toByte())}
    }.array()
    // A standard MP4 free box is skipped by players that do not use the preview.
    fun attachTo(audio:ByteArray):ByteArray=ByteBuffer.allocate(audio.size+BOX).apply {
        put(audio);putInt(BOX);put(signature);put(pack())
    }.array()
    companion object {
        const val COLUMNS=44
        private const val PACKED=4+COLUMNS
        private const val BOX=16+PACKED
        private val signature="freeSUBMWAV1".toByteArray(Charsets.US_ASCII)
        private val decoder=Dispatchers.Default.limitedParallelism(2)
        fun unpack(bytes:ByteArray):VoiceWaveform? {
            if(bytes.size!=PACKED) return null
            val buffer=ByteBuffer.wrap(bytes)
            val duration=buffer.int
            if(duration <= 0) return null
            return VoiceWaveform(duration).apply {for(i in levels.indices) levels[i]=(buffer.get().toInt() and 255)/255f}
        }
        fun embedded(bytes:ByteArray):VoiceWaveform? {
            if(bytes.size<BOX) return null
            val start=bytes.size-BOX
            if(ByteBuffer.wrap(bytes,start,4).int!=BOX || signature.indices.any {bytes[start+4+it]!=signature[it]}) return null
            return unpack(bytes.copyOfRange(start+16,bytes.size))
        }
        fun fromPeaks(duration:Int,peaks:List<Pair<Int,Int>>):VoiceWaveform? {
            if(peaks.isEmpty() || duration !in 1..65_000) return null
            val maximum=peaks.maxOf {it.second}.coerceAtLeast(600)
            return VoiceWaveform(duration).apply {
                var sample=0
                for(i in levels.indices) {
                    val time=(i+.5)*duration/COLUMNS
                    while(sample+1<peaks.size && abs(peaks[sample+1].first-time)<abs(peaks[sample].first-time)) sample++
                    levels[i]=sqrt(peaks[sample].second.toFloat()/maximum)
                }
            }
        }
        suspend fun load(key:String,cache:AttachmentCache?=null,awaitIdle:suspend ()->Unit={},bytes:suspend ()->ByteArray):VoiceWaveform {
            awaitIdle()
            cache?.readWaveform(key)?.let(::unpack)?.let {return it}
            val source=bytes()
            val wave=embedded(source) ?: withContext(mediaPreviewWorker) {
                decode(source,awaitIdle,columns={ COLUMNS }).let { (duration,levels) ->
                    val peak=levels.max().coerceAtLeast(.025f)
                    VoiceWaveform((duration/1000).toInt()).apply {
                        for(i in levels.indices) this.levels[i]=sqrt(levels[i]/peak)
                    }
                }
            }
            cache?.storeWaveform(key,wave.pack())
            return wave
        }

        suspend fun videoLevels(bytes:ByteArray):VideoAudioEnvelope = withContext(decoder) {
            val (duration,levels)=decode(bytes,columns={ ((it+23_999L)/24_000L).coerceIn(1L,12_000L).toInt() })
            VideoAudioEnvelope(duration,levels)
        }

        internal suspend fun musicTempo(bytes:ByteArray,startMs:Int):Float? = withContext(decoder) {
            val start=startMs*1000L
            val window=MusicTempoWindow(start)
            decode(bytes,columns={0},startUs=start,endUs=start+MusicTempoWindow.WINDOW_MS*1000L,readPcm=window::read)
            window.estimate()
        }

        internal suspend fun spectrumWindow(bytes:ByteArray,startMs:Int):Array<FloatArray> = withContext(decoder) {
            val time=startMs*1000L
            val analysis=AudioSpectrumWindow(time)
            decode(bytes,columns={0},startUs=time,endUs=time+AudioSpectrumWindow.WINDOW_MS*1000L,readPcm=analysis::read)
            analysis.bands()
        }

        private suspend fun decode(bytes:ByteArray,awaitIdle:suspend ()->Unit={},columns:(Long)->Int,
            startUs:Long=0L,endUs:Long=Long.MAX_VALUE,
            readPcm:((ByteBuffer,Int,Int,Long,Int,Int)->Unit)?=null):Pair<Long,FloatArray> {
            val extractor=MediaExtractor()
            try {
                extractor.setDataSource(AudioBytes(bytes))
                val track=(0 until extractor.trackCount).first {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true
                }
                extractor.selectTrack(track)
                val format=extractor.getTrackFormat(track)
                val duration=format.getLong(MediaFormat.KEY_DURATION)
                require(duration in 1..Int.MAX_VALUE.toLong()*1000)
                val windowCount=columns(duration)
                if(startUs>=duration) return duration to FloatArray(windowCount)
                if(startUs>0L) extractor.seekTo(startUs,MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val codec=MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
                try {
                    codec.configure(format,null,null,0)
                    codec.start()
                    var rate=format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    var channels=format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    var ended=false
                    val energy=DoubleArray(windowCount)
                    val counts=IntArray(windowCount)
                    val info=MediaCodec.BufferInfo()
                    var deadline=SystemClock.elapsedRealtime()+((minOf(duration,endUs)-startUs)/4000).coerceIn(15_000L,120_000L)
                    while(SystemClock.elapsedRealtime()<deadline) {
                        currentCoroutineContext().ensureActive()
                        val beforeWait=SystemClock.elapsedRealtime()
                        awaitIdle()
                        deadline+=SystemClock.elapsedRealtime()-beforeWait
                        if(!ended) {
                            val input=codec.dequeueInputBuffer(5000)
                            if(input>=0) {
                                val buffer=checkNotNull(codec.getInputBuffer(input))
                                val size=extractor.readSampleData(buffer,0)
                                val timestamp=extractor.sampleTime
                                ended=size<0 || timestamp>=endUs
                                codec.queueInputBuffer(input,0,if(ended) 0 else size,timestamp.coerceAtLeast(0),if(ended) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                                if(!ended) extractor.advance()
                            }
                        }
                        val output=codec.dequeueOutputBuffer(info,5000)
                        if(output==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val pcm=codec.outputFormat
                            rate=pcm.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels=pcm.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            require(!pcm.containsKey(MediaFormat.KEY_PCM_ENCODING) || pcm.getInteger(MediaFormat.KEY_PCM_ENCODING)==AudioFormat.ENCODING_PCM_16BIT)
                        }
                        if(output<0) continue
                        if(info.size>0) {
                            val pcm=checkNotNull(codec.getOutputBuffer(output)).order(ByteOrder.nativeOrder())
                            val frames=info.size/(channels*2)
                            if(readPcm!=null) readPcm(pcm,info.offset,frames,info.presentationTimeUs,rate,channels)
                            else for(frame in 0 until frames step 8) {
                                val time=info.presentationTimeUs+frame*1_000_000L/rate
                                val column=(time*windowCount/duration).toInt().coerceIn(0,windowCount-1)
                                val offset=info.offset+frame*channels*2
                                for(channel in 0 until channels) {
                                    val sample=pcm.getShort(offset+channel*2)/32768.0
                                    energy[column]+=sample*sample
                                }
                                counts[column]+=channels
                            }
                        }
                        codec.releaseOutputBuffer(output,false)
                        if(info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM!=0) {
                            return duration to FloatArray(windowCount) { sqrt(energy[it]/counts[it].coerceAtLeast(1)).toFloat() }
                        }
                    }
                    error("Audio decoder timed out")
                } finally { codec.release() }
            } finally { extractor.release() }
        }
    }
}
