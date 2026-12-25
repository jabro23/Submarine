package app.submarine.data

import java.nio.ByteBuffer
import kotlin.math.*

/** A short decoded window, not a second playback stream. */
internal class MusicTempoWindow(private val startUs:Long) {
    private val sums=DoubleArray(NEW_SAMPLE_COUNT)
    private val counts=IntArray(NEW_SAMPLE_COUNT)
    private var low=0f
    fun read(pcm:ByteBuffer,offset:Int,frames:Int,firstUs:Long,rate:Int,channels:Int) {
        if(rate<=0 || channels<=0) return
        val stride=(rate/4000).coerceAtLeast(1)
        val smoothing=(1.0-exp(-2.0*PI*150*stride/rate)).toFloat()
        for(frame in 0 until frames step stride) {
            val relative=firstUs-startUs+frame*1_000_000L/rate
            if(relative<0) continue
            val index=(relative/(STEP_MS*1000L)).toInt()
            if(index>=sums.size) break
            val at=offset+frame*channels*2
            val sample=pcm.getShort(at)/32768f
            low+=smoothing*(sample-low)
            sums[index]+=.7*low*low+.3*sample*sample
            counts[index]++
        }
    }

    fun estimate():Float? {
        val levels=FloatArray(sums.size) { sqrt(sums[it]/counts[it].coerceAtLeast(1)).toFloat() }
        return estimateMusicTempo(levels)
    }

    companion object {
        const val STEP_MS=20
        const val WINDOW_MS=12_000
        private const val NEW_SAMPLE_COUNT=WINDOW_MS/STEP_MS
    }
}

internal fun estimateMusicTempo(levels:FloatArray):Float? {
    val attacks=FloatArray(levels.size)
    for(i in 2 until levels.size) attacks[i]=(levels[i]-levels[i-2]).coerceAtLeast(0f)
    val power=attacks.sumOf { (it*it).toDouble() }
    if(power<.00001) return null
    val scores=FloatArray(46)
    for(lag in 15..45) {
        var correlation=0.0
        for(i in lag until attacks.size) correlation+=attacks[i]*attacks[i-lag]
        scores[lag]=(correlation/power).toFloat()
    }
    val best=(15..45).maxByOrNull { lag ->
        val bpm=3000f/lag
        scores[lag]*(if(bpm in 85f..165f) 1f else .85f)
    } ?: return null
    if(scores[best]<.09f) return null
    val left=scores[best-1]
    val middle=scores[best]
    val right=scores.getOrElse(best+1) { 0f }
    val difference=left+right-2*middle
    val correction=if(difference<-.001f) ((left-right)/(.5f*4f*difference)).coerceIn(-.5f,.5f) else 0f
    return 3000f/(best+correction)
}
