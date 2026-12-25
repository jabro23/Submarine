package app.submarine.ui

import android.media.MediaPlayer
import android.media.MediaMetadataRetriever
import androidx.compose.runtime.*
import app.submarine.core.messages
import app.submarine.core.Attachment
import app.submarine.core.attachmentOwner
import app.submarine.data.AudioBytes
import app.submarine.data.AudioSpectrumTrack
import app.submarine.data.Repository
import kotlinx.coroutines.*

internal object SharedAudio {
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.Main.immediate)
    private var load:Job?=null
    private var ticker:Job?=null
    private var tempoJob:Job?=null
    private var player:MediaPlayer?=null
    private var seekInFlight=false
    private var queuedSeek:Int?=null
    var recording by mutableStateOf(false)
        private set
    private var videoOwner:Any?=null
    private var pauseVideo:(()->Unit)?=null
    var videoPlaying by mutableStateOf(false)
        private set
    private val videoBlocksAudio get()=recording || videoPlaying
    var author by mutableStateOf("")
        private set
    var fileId by mutableStateOf<String?>(null)
        private set
    var ready by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    var playing by mutableStateOf(false)
        private set
    var duration by mutableIntStateOf(0)
        private set
    var position by mutableIntStateOf(0)
        private set
    var spectrumTrack by mutableStateOf<AudioSpectrumTrack?>(null)
        private set
    private data class TrackMetadata(val title:String?,val bitrate:Int?)
    private var metadata by mutableStateOf<TrackMetadata?>(null)
    val headerTrackTitle get()=metadata?.title ?: trackTitle
    val trackBitrate get()=metadata?.bitrate
    val isVoiceTrack get()=tracks.getOrNull(index)?.second?.mime=="audio/x-submarine-voice"
    private var context:android.content.Context?=null
    private var repository:Repository?=null
    private var tracks=emptyList<Pair<String,Attachment>>()
    private var index by mutableIntStateOf(-1)
    val hasPrevious get()=index>0
    val hasNext get()=index>=0 && index<tracks.lastIndex
    val trackTitle: String get() {
        val file = tracks.getOrNull(index)?.second ?: return ""
        return if (file.mime == "audio/x-submarine-voice") "Голосовое сообщение" else file.name
    }
    private fun notifyPlayer(){
        val settings = repository?.state?.value ?: return
        context?.let {
            AudioNotice.update(it, tracks.getOrNull(index)?.second, settings.originAudioPlayer,
                settings.originCaption)
        }
    }
    fun refreshNotice(){ if(fileId!=null) notifyPlayer() }
    fun skip(direction:Int){
        if(videoBlocksAudio) return
        val next=index+direction
        val track=tracks.getOrNull(next) ?: return
        repository?.let { start(it,track.first,track.second,next) }
    }
    fun close(){
        context?.let(AudioNotice::dismiss)
        tracks=emptyList();index=-1;repository=null;context=null
        release()
    }
    private fun release(){
        load?.cancel();ticker?.cancel();tempoJob?.cancel()
        val old=player;player=null;old?.release()
        seekInFlight=false;queuedSeek=null
        ready=false;failed=false;playing=false;position=0;duration=0;fileId=null
        spectrumTrack=null
        metadata=null
    }
    fun seek(ms:Int){
        val current=player ?: return
        if(!ready)return
        position=ms.coerceIn(0,duration)
        if(seekInFlight){queuedSeek=position;return}
        seekInFlight=true
        current.seekTo(position.toLong(),MediaPlayer.SEEK_CLOSEST)
        notifyPlayer()
    }
    fun seekRelative(offset:Int){
        val current=player ?: return
        if(ready) {
            val base=if(seekInFlight) position else current.currentPosition
            seek((base.toLong()+offset).coerceIn(0L,duration.toLong()).toInt())
        }
    }
    fun spectrumPositionMs():Int =
        if(playing && !seekInFlight) player?.currentPosition ?: position else position
    fun pauseForRadiogram() {
        if(ready && playing) player?.let(::pause) else if(!ready && player!=null) close()
    }
    fun toggle(){
        val current=player ?: return
        if(!ready)return
        if(playing){pause(current);return}
        if(videoBlocksAudio)return
        RadiogramPlayer.stop()
        current.start();playing=true;notifyPlayer()
        ticker=scope.launch { while(isActive && playing){
            if(!seekInFlight) {
                position=current.currentPosition
                AudioNotice.tickPlaybackTime(position, duration)
            }
            delay(200)
        } }
    }
    fun recording(active:Boolean) {
        recording=active
        if(active) {
            pauseVideo?.invoke()
            RadiogramPlayer.stop()
            if(ready && playing) player?.let(::pause)
        }
    }
    fun videoPlayback(owner:Any,active:Boolean,pause:(()->Unit)?=null) {
        if(active) {
            RadiogramPlayer.stop()
            videoOwner=owner
            pauseVideo=pause
            videoPlaying=true
            if(ready && playing) player?.let(::pause)
        } else if(videoOwner===owner) {
            videoOwner=null
            pauseVideo=null
            videoPlaying=false
        }
    }
    private fun pause(current:MediaPlayer) {
        current.pause()
        if(!seekInFlight) position=current.currentPosition
        playing=false
        ticker?.cancel()
        notifyPlayer()
    }
    fun play(app:android.content.Context,repo:Repository,owner:String,file:Attachment,chat:String?){
        if(videoBlocksAudio)return
        if(author==owner && fileId==file.id && !failed){toggle();return}
        val state=repo.state.value
        val group=state.groups.find { it.id==chat }
        val candidates=when {
            group!=null -> group.lines.mapNotNull { line -> line.attachment?.let { line.attachmentOwner(group) to it } }
            chat!=null -> messages(state,chat,repo.identity.id).filterNot {it.deleted}.mapNotNull { m -> m.base.attachment?.let { m.base.origin to it } }
            else -> emptyList()
        }.filter { it.second.mime.startsWith("audio/") }
        val selected=candidates.indexOfFirst { it.first==owner && it.second.id==file.id }
        tracks=if(selected>=0) candidates else listOf(owner to file)
        context=app;repository=repo
        start(repo,owner,file,selected.coerceAtLeast(0))
    }
    private fun start(repo:Repository,owner:String,file:Attachment,at:Int){
        RadiogramPlayer.stop()
        release();index=at;author=owner;fileId=file.id;notifyPlayer()
        val current=MediaPlayer();player=current
        fun fail(){if(player===current){close();author=owner;fileId=file.id;failed=true}}
        load=scope.launch {
            try {
                val bytes=repo.attachmentBytes(owner,file)
                current.setDataSource(AudioBytes(bytes))
                val spectrum=AudioSpectrumTrack(bytes)
                spectrumTrack=spectrum
                if(!isVoiceTrack && app.submarine.core.PetKind.DANCER in repo.state.value.activePets) {
                    tempoJob=scope.launch { spectrum.tempoAt(0) }
                }
                current.setOnSeekCompleteListener { completed ->
                    if(player!==completed)return@setOnSeekCompleteListener
                    seekInFlight=false
                    val next=queuedSeek
                    queuedSeek=null
                    if(next!=null) seek(next) else { position=completed.currentPosition;notifyPlayer() }
                }
                current.setOnPreparedListener {
                    if(player===it) {
                        duration=it.duration.coerceAtLeast(1)
                        ready=true
                        if(videoBlocksAudio) notifyPlayer() else toggle()
                    }
                }
                current.setOnCompletionListener { completed ->
                    if (player !== completed) return@setOnCompletionListener
                    playing = false
                    ticker?.cancel()
                    val settings = repo.state.value
                    when {
                        settings.repeatAudio -> {
                            position = 0
                            toggle() // MediaPlayer restarts from the beginning after completion.
                        }
                        settings.autoNextAudio && hasNext -> skip(1)
                        file.mime == "audio/x-submarine-voice" && settings.closeVoicePlayerOnEnd -> close()
                        else -> { seek(0); notifyPlayer() }
                    }
                }
                current.setOnErrorListener { _,_,_ -> fail();true }
                current.prepareAsync()
                val info=withContext(Dispatchers.IO) {
                    runCatching {
                        app.submarine.data.withRetriever { retriever ->
                            retriever.setDataSource(AudioBytes(bytes))
                            TrackMetadata(
                                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim()?.takeIf { it.isNotEmpty() },
                                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull()?.takeIf { it>0 }
                            )
                        }
                    }.getOrNull()
                }
                if(player===current) metadata=info
            } catch(e:CancellationException){throw e} catch(_:Exception){fail()}
        }
    }
}
