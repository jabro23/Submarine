package app.submarine.ui

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.media.VolumeShaper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import app.submarine.R
import app.submarine.core.MorseTimeline
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

internal enum class RadioStyle(val title:String) {
    RECEIVER("Радиоприёмник"), TERMINAL("Терминал связи"), SONAR("Гидроакустическая станция")
}
internal enum class RadioSpeed(val rate:Float,val label:String,val preference:Int) {
    NORMAL(1f,"×1",1), FASTER(1.5f,"×1,5",15), DOUBLE(2f,"×2",2);

    fun next()=entries[(ordinal+1)%entries.size]
    fun elapsed(ms:Int)=(ms/rate).toInt()
}

internal data class RadioOptions(
    val style:RadioStyle=RadioStyle.SONAR,val speed:RadioSpeed=RadioSpeed.FASTER,val frequency:Int=700,
    val noise:Boolean=true,val volume:Int=20,val analog:Boolean=false,val glow:Boolean=true,
    val requireSound:Boolean=true
)

internal val updatedRadioOptions=mutableStateOf<RadioOptions?>(null)
internal fun radioSoundRequired(context:Context)=(updatedRadioOptions.value ?: radioOptions(context)).requireSound
private val radioMacroOverride=mutableStateOf<Boolean?>(null)
private val radioSendingOverride=mutableStateOf<Boolean?>(null)
private const val RADIO_SENDING_CHOICE="allow-sending"
private const val RADIO_SPEED_CHOICE="default-playback-speed"
private const val RADIO_STYLE_CHOICE="display-style"

@Composable internal fun radioMacroEnabled():Boolean {
    val context=LocalContext.current
    val saved=remember(context) { context.getSharedPreferences("radiogram-options",0).getBoolean("sending-enabled",false) }
    return radioMacroOverride.value ?: saved
}

internal fun setRadioMacroEnabled(context:Context,enabled:Boolean) {
    context.getSharedPreferences("radiogram-options",0).edit().putBoolean("sending-enabled",enabled).apply()
    radioMacroOverride.value=enabled
}

@Composable internal fun radioSendingEnabled():Boolean {
    val context=LocalContext.current
    val saved=remember(context) { context.getSharedPreferences("radiogram-options",0).getBoolean(RADIO_SENDING_CHOICE,true) }
    return radioSendingOverride.value ?: saved
}

internal fun setRadioSendingEnabled(context:Context,enabled:Boolean) {
    context.getSharedPreferences("radiogram-options",0).edit().putBoolean(RADIO_SENDING_CHOICE,enabled).apply()
    radioSendingOverride.value=enabled
}

internal fun radioOptions(context:Context):RadioOptions = context.getSharedPreferences("radiogram-options",0).let { prefs ->
    val explicitStyle=prefs.getString(RADIO_STYLE_CHOICE,null)
    val explicitSpeed=RadioSpeed.entries.firstOrNull { it.preference==prefs.getInt(RADIO_SPEED_CHOICE,0) }
    // Older builds saved ×1 even when only an unrelated setting was changed.
    val speed=explicitSpeed ?: if(prefs.getInt("speed",0)==RadioSpeed.DOUBLE.preference) RadioSpeed.DOUBLE else RadioSpeed.FASTER
    // The old key also contained the default terminal style after unrelated changes.
    val style=RadioStyle.entries.firstOrNull { it.name==explicitStyle }
        ?: if(prefs.getString("style",null)==RadioStyle.RECEIVER.name) RadioStyle.RECEIVER else RadioStyle.SONAR
    RadioOptions(style,
        speed,
        prefs.getInt("frequency",700).coerceIn(450,950),
        prefs.getBoolean("recorded-noise",true),prefs.getInt("volume",20).coerceIn(0,30),
        prefs.getBoolean("analog",false),prefs.getBoolean("glow",true),prefs.getBoolean("require-sound",true))
}

internal fun saveRadioOptions(context:Context,options:RadioOptions,saveSpeed:Boolean=false,saveStyle:Boolean=false) {
    updatedRadioOptions.value=options
    context.getSharedPreferences("radiogram-options",0).edit().apply {
        if(saveStyle) putString(RADIO_STYLE_CHOICE,options.style.name)
        if(saveSpeed) putInt(RADIO_SPEED_CHOICE,options.speed.preference)
    }
        .putInt("frequency",options.frequency).putBoolean("recorded-noise",options.noise)
        .putInt("volume",options.volume).putBoolean("analog",options.analog).putBoolean("glow",options.glow)
        .putBoolean("require-sound",options.requireSound).apply()
}

internal data class RadioProgress(
    val position:Int=0,val revealed:Int=0,val complete:Boolean=false,val playing:Boolean=false,val loading:Boolean=false,
    val speed:RadioSpeed?=null,val failed:Boolean=false,val needsSound:Boolean=false,val playbackSpeed:RadioSpeed?=null
)

internal class RadioHistory(context:Context):SQLiteOpenHelper(context,"radiograms.db",null,1) {
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE progress (id TEXT PRIMARY KEY, position INTEGER NOT NULL, revealed INTEGER NOT NULL, complete INTEGER NOT NULL)")
    }

    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int)=Unit

    fun read(id:String):RadioProgress = readableDatabase.rawQuery("SELECT position,revealed,complete FROM progress WHERE id=?",arrayOf(id)).use {
        if(it.moveToFirst()) RadioProgress(it.getInt(0),it.getInt(1),it.getInt(2)!=0) else RadioProgress()
    }

    fun write(id:String,progress:RadioProgress) {
        writableDatabase.insertWithOnConflict("progress",null,ContentValues().apply {
            put("id",id); put("position",progress.position); put("revealed",progress.revealed); put("complete",progress.complete)
        },SQLiteDatabase.CONFLICT_REPLACE)
    }
}

internal object RadiogramPlayer {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private val storage=Dispatchers.IO.limitedParallelism(1)
    private val progress=mutableStateMapOf<String,RadioProgress>()
    private var history:RadioHistory?=null
    private var active:String?=null
    private var timeline:MorseTimeline?=null
    private var persistent=false
    private var player:MediaPlayer?=null
    private var ticker:Job?=null
    private var audio:AudioManager?=null
    private var focus:AudioFocusRequest?=null
    private var startFade:VolumeShaper?=null
    private var stopFade:VolumeShaper?=null
    private var stopDelay:Job?=null
    private var ambience:RadioAmbience?=null

    fun state(key:String)=progress[key] ?: RadioProgress()
    fun hasCachedProgress(key:String)=key in progress
    private fun history(context:Context)=history ?: RadioHistory(context.applicationContext).also { history=it }

    suspend fun load(context:Context,key:String) {
        if(progress[key]!=null) return
        val db=history(context)
        val value=withContext(storage) { runCatching { db.read(key) }.getOrDefault(RadioProgress()) }
        if(progress[key]==null && value!=RadioProgress()) progress[key]=value
    }

    private fun persist(key:String,value:RadioProgress) {
        val db=history ?: return
        scope.launch(storage) { runCatching { db.write(key,value) } }
    }

    fun reveal(context:Context,key:String,total:Int) {
        if(radioSoundRequired(context)) return
        history(context)
        val value=state(key).copy(revealed=total,complete=true,failed=false)
        progress[key]=value
        persist(key,value)
    }

    fun disposePreview(key:String) {
        pause(key)
        progress.remove(key)
    }

    fun speed(key:String,value:RadioSpeed) {
        progress[key]=state(key).copy(speed=value,playbackSpeed=value.takeIf { active==key })
        if(active==key && state(key).playing) {
            val current=player ?: return
            runCatching { current.playbackParams=PlaybackParams().allowDefaults().setSpeed(value.rate).setPitch(1f) }
                .onFailure { pause(key) }
        }
    }

    fun toggle(context:Context,key:String,track:MorseTimeline,options:RadioOptions,save:Boolean) {
        if(SharedAudio.recording) return
        if(active==key) { pauseWithFade(key); return }
        stop()
        if(track.duration<=0) return
        val app=context.applicationContext
        if(save) history(app)
        val previous=state(key)
        val manager=app.getSystemService(AudioManager::class.java)
        if(options.requireSound && !manager.hasMediaVolume()) {
            progress[key]=previous.copy(needsSound=true,failed=false)
            return
        }
        val start=previous.position.takeIf { it<track.duration } ?: 0
        val speed=previous.speed ?: options.speed
        SharedAudio.pauseForRadiogram()
        val attributes=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        val current=MediaPlayer()
        val request=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setWillPauseWhenDucked(true).setOnAudioFocusChangeListener { change ->
                if(change<0) scope.launch { if(player===current) pause(key) }
            }.build()
        if(manager.requestAudioFocus(request)!=AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            current.release()
            progress[key]=previous.copy(failed=true)
            return
        }
        active=key; timeline=track; persistent=save; player=current; audio=manager; focus=request
        progress[key]=previous.copy(position=start,playbackSpeed=speed,loading=true,failed=false,needsSound=false)
        fun begin() {
            if(player!==current) return
            runCatching {
                startFade=current.radioFade(0f,1f)
                current.playbackParams=PlaybackParams().allowDefaults().setSpeed((state(key).playbackSpeed ?: speed).rate).setPitch(1f)
                current.start()
                progress[key]=state(key).copy(playing=true,loading=false)
                ticker=scope.launch {
                    var written=start
                    while(isActive && player===current) {
                        if((updatedRadioOptions.value ?: options).requireSound && !manager.hasMediaVolume()) {
                            finish(key)
                            progress[key]=state(key).copy(needsSound=true)
                            break
                        }
                        val now=capture(key,current.currentPosition.coerceIn(0,track.duration))
                        if(save && now.position-written>=1000) { persist(key,now); written=now.position }
                        delay(24)
                    }
                }
            }.onFailure { fail(key) }
        }
        runCatching {
            current.setAudioAttributes(attributes)
            val noise=if(options.noise && options.volume>0) ambience ?: RadioAmbience.load(app).also { ambience=it } else null
            current.setDataSource(RadioWave(track,options,noise))
            current.setOnPreparedListener {
                if(player===it) {
                    if(start>0) it.seekTo(start.toLong(),MediaPlayer.SEEK_CLOSEST)
                    else begin()
                }
            }
            current.setOnSeekCompleteListener { begin() }
            current.setOnErrorListener { _,_,_ -> if(player===current) fail(key); true }
            current.setOnCompletionListener {
                if(player===it) {
                    progress[key]=capture(key,track.duration).copy(complete=true,revealed=track.text.length)
                    finish(key)
                }
            }
            current.prepareAsync()
        }.onFailure { fail(key) }
    }

    private fun fail(key:String) {
        finish(key)
        progress[key]=state(key).copy(failed=true)
    }

    private fun capture(key:String,position:Int):RadioProgress {
        val previous=state(key)
        val revealed=timeline?.lastLetterAt(position)?.textEnd ?: 0
        return previous.copy(position=position,revealed=maxOf(previous.revealed,revealed)).also { progress[key]=it }
    }

    fun pause(key:String) {
        if(active!=key) return
        if(state(key).playing) player?.let { runCatching { capture(key,it.currentPosition) } }
        finish(key)
    }

    private fun pauseWithFade(key:String) {
        val current=player ?: return
        if(!state(key).playing) { pause(key); return }
        if(stopDelay!=null) return
        stopFade=runCatching { current.radioFade(1f,0f) }.getOrNull()
        if(stopFade==null) { pause(key); return }
        stopDelay=scope.launch {
            delay(RADIO_FADE_MS)
            if(player===current) pause(key)
        }
    }

    fun stop() { active?.let(::pause) }

    private fun finish(key:String) {
        ticker?.cancel(); ticker=null
        stopDelay?.cancel(); stopDelay=null
        val old=player
        player=null; active=null; timeline=null
        old?.release()
        startFade=null; stopFade=null
        focus?.let { audio?.abandonAudioFocusRequest(it) }
        focus=null; audio=null
        val value=state(key).copy(playing=false,loading=false,playbackSpeed=null)
        progress[key]=value
        if(persistent) persist(key,value)
        persistent=false
    }
}

private const val RADIO_FADE_MS=12L
private const val RADIO_COMPLETION_FADE_MS=32L
private const val RADIO_TRAILING_MS=120
private fun AudioManager.hasMediaVolume()=getStreamVolume(AudioManager.STREAM_MUSIC)>0 && !isStreamMute(AudioManager.STREAM_MUSIC)

private fun MediaPlayer.radioFade(from:Float,to:Float):VolumeShaper =
    createVolumeShaper(VolumeShaper.Configuration.Builder().setDuration(RADIO_FADE_MS)
        .setCurve(floatArrayOf(0f,1f),floatArrayOf(from,to))
        .setInterpolatorType(VolumeShaper.Configuration.INTERPOLATOR_TYPE_CUBIC_MONOTONIC)
        .build()).also { it.apply(VolumeShaper.Operation.PLAY) }

/** Mono 16 kHz PCM with a short crossfade across the loop boundary. */
internal class RadioAmbience(private val pcm:ShortArray) {
    val crossfade=minOf(960,pcm.size/4)
    val period=pcm.size-crossfade

    fun sample(frame:Int):Double {
        val i=frame%period
        if(i>=crossfade) return pcm[i].toDouble()
        val mix=i.toDouble()/crossfade
        return pcm[period+i]*(1-mix)+pcm[i]*mix
    }

    companion object {
        fun load(context:Context):RadioAmbience {
            val bytes=context.resources.openRawResource(R.raw.radio_ambience).use { it.readBytes() }
            val pcm=ShortArray(bytes.size/2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
            return RadioAmbience(pcm)
        }
    }
}

/** Virtual PCM WAV read by MediaPlayer. Seeking rebuilds the same tone and ambience position. */
internal class RadioWave(private val track:MorseTimeline,private val options:RadioOptions,
    private val ambience:RadioAmbience?=null):MediaDataSource() {
    private val rate=16_000
    // Let the last Morse mark finish before fading the receiver ambience.
    private val samples=(track.duration+RADIO_TRAILING_MS)*16
    private val header=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(samples*2+36); put("WAVEfmt ".toByteArray())
        putInt(16); putShort(1); putShort(1); putInt(rate); putInt(rate*2); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(samples*2)
    }.array()

    override fun getSize()=44L+samples*2L
    override fun close()=Unit

    override fun readAt(position:Long,buffer:ByteArray,offset:Int,size:Int):Int {
        if(size==0) return 0
        if(position !in 0 until getSize()) return -1
        val length=minOf(size.toLong(),getSize()-position).toInt()
        var cachedIndex=-1
        var value=0
        for(i in 0 until length) {
            val byte=(position+i).toInt()
            buffer[offset+i]=if(byte<44) header[byte] else {
                val pcm=byte-44
                val frame=pcm/2
                if(frame!=cachedIndex) { value=sample(frame); cachedIndex=frame }
                (value shr ((pcm and 1)*8)).toByte()
            }
        }
        return length
    }

    private fun sample(frame:Int):Int {
        val pulse=track.pulseAt(frame/16)
        val tone=if(pulse==null) 0.0 else {
            val edge=minOf(frame-pulse.start*16,pulse.end*16-frame)
            val envelope=(edge/112.0).coerceIn(0.0,1.0)
            sin(2*PI*options.frequency*frame/rate)*envelope*9500
        }
        val fade=minOf(1.0,frame/(RADIO_FADE_MS*16.0),(samples-1-frame)/(RADIO_COMPLETION_FADE_MS*16.0))
        val hash=(frame*0x45d9f3b).let { (it xor (it ushr 16))*0x45d9f3b }
        val background=if(options.noise) ambience?.sample(frame) ?: 0.0 else 0.0
        val noise=(background/(1+abs(background)/6500.0))*options.volume/28.0
        val click=if(options.analog && frame<240) sin(frame*.53)*(240-frame)*2 else 0.0
        val crackle=if(options.analog && (hash and 0x7fff)==0) 750.0 else 0.0
        return ((tone+noise+crackle+click)*fade).toInt().coerceIn(-32768,32767)
    }
}
