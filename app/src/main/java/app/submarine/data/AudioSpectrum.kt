package app.submarine.data

import java.nio.ByteBuffer
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/** Small, seekable PCM spectrum cache for the attachment currently playing. */
internal class AudioSpectrumTrack(private val bytes:ByteArray) {
    private val cache=linkedMapOf<Int,Array<FloatArray>>()
    private val lock=Mutex()
    private val tempoLock=Mutex()
    private val tempoCache=linkedMapOf<Int,Float?>()

    suspend fun tempoAt(positionMs:Int):Float? = tempoLock.withLock {
        val window=(positionMs.coerceAtLeast(0)/5000)*5000
        if(window in tempoCache) return@withLock tempoCache[window]
        val tempo=try { VoiceWaveform.musicTempo(bytes,(window-2500).coerceAtLeast(0)) }
        catch(e:kotlinx.coroutines.CancellationException) { throw e }
        catch(_:Exception) { null }
        tempoCache[window]=tempo
        if(tempoCache.size>4) tempoCache.remove(tempoCache.keys.first())
        tempo
    }
    private suspend fun windowAt(start:Int):Array<FloatArray> {
        lock.withLock { cache.remove(start)?.let { cache[start]=it; return it } }
        val bands=VoiceWaveform.spectrumWindow(bytes,start)
        return lock.withLock {
            cache[start]=bands
            if(cache.size>3) cache.remove(cache.keys.first())
            bands
        }
    }

    suspend fun prepareWindowAt(startMs:Int) {
        windowAt(startMs)
    }

    suspend fun bandsAt(positionMs:Int):FloatArray {
        val start=positionMs/AudioSpectrumWindow.WINDOW_MS*AudioSpectrumWindow.WINDOW_MS
        val bands=windowAt(start)
        val elapsed=positionMs-start
        val index=elapsed/AudioSpectrumWindow.FRAME_MS
        val current=bands[index]
        val next=bands.getOrNull(index+1) ?: return current
        val fraction=(elapsed%AudioSpectrumWindow.FRAME_MS).toFloat()/AudioSpectrumWindow.FRAME_MS
        return FloatArray(current.size) { i -> current[i]+(next[i]-current[i])*fraction }
    }
}

internal class AudioSpectrumWindow(private val startUs:Long) {
    private val samples=Array(FRAMES) { FloatArray(FFT_SIZE) }
    private val counts=IntArray(FRAMES)
    private var sampleRate=0

    fun read(pcm:ByteBuffer,offset:Int,frames:Int,firstUs:Long,rate:Int,channels:Int) {
        if(rate<=0 || channels<=0) return
        sampleRate=rate
        for(frame in 0 until frames) {
            val relative=firstUs-startUs+frame*1_000_000L/rate
            if(relative<0) continue
            val slot=(relative/(FRAME_MS*1000L)).toInt()
            if(slot>=FRAMES) break
            val count=counts[slot]
            if(count==FFT_SIZE) continue
            val base=offset+frame*channels*2
            var sample=0
            for(channel in 0 until channels) sample+=pcm.getShort(base+channel*2)
            samples[slot][count]=sample/(channels*32768f)
            counts[slot]=count+1
        }
    }

    fun bands():Array<FloatArray> = Array(FRAMES) { frame ->
        if(counts[frame]==0) FloatArray(BAND_COUNT) else frequencyBands(samples[frame],sampleRate)
    }

    companion object {
        const val FRAME_MS=80
        private const val FRAMES=40
        const val WINDOW_MS=FRAMES*FRAME_MS
        const val BAND_COUNT=24
        private const val FFT_BITS=10
        internal const val FFT_SIZE=1 shl FFT_BITS
        private val edges=intArrayOf(45,65,95,120,150,185,230,290,360,450,560,700,880,1110,1400,
            1750,2200,2750,3400,4285,5400,6780,8500,10900,14000)
        private val taper=FloatArray(FFT_SIZE) { (.5-.5*cos(2*PI*it/(FFT_SIZE-1))).toFloat() }
        private val reverse=IntArray(FFT_SIZE) { Integer.reverse(it) ushr (32-FFT_BITS) }
        private val waveCos=FloatArray(FFT_SIZE/2) { cos(2*PI*it/FFT_SIZE).toFloat() }
        private val waveSin=FloatArray(FFT_SIZE/2) { -sin(2*PI*it/FFT_SIZE).toFloat() }

        internal fun frequencyBands(samples:FloatArray,rate:Int):FloatArray {
            val real=FloatArray(FFT_SIZE) { samples[reverse[it]]*taper[reverse[it]] }
            val imaginary=FloatArray(FFT_SIZE)
            var size=2
            while(size<=FFT_SIZE) {
                val half=size/2
                val step=FFT_SIZE/size
                for(start in 0 until FFT_SIZE step size) {
                    for(index in 0 until half) {
                        val next=start+index+half
                        val current=start+index
                        val c=waveCos[index*step]
                        val s=waveSin[index*step]
                        val r=real[next]*c-imaginary[next]*s
                        val i=real[next]*s+imaginary[next]*c
                        real[next]=real[current]-r
                        imaginary[next]=imaginary[current]-i
                        real[current]+=r
                        imaginary[current]+=i
                    }
                }
                size*=2
            }
            return FloatArray(BAND_COUNT) { band ->
                val first=((edges[band]*FFT_SIZE+rate-1)/rate).coerceIn(1,FFT_SIZE/2)
                val end=((edges[band+1]*FFT_SIZE+rate-1)/rate).coerceIn(minOf(first+1,FFT_SIZE/2),FFT_SIZE/2)
                var peak=0f
                for(index in first until end) peak=maxOf(peak,real[index]*real[index]+imaginary[index]*imaginary[index])
                val amplitude=sqrt(peak)/(FFT_SIZE*.25f)
                (ln(1f+amplitude*48f)/ln(49f)).coerceIn(0f,1f)
            }
        }
    }
}
