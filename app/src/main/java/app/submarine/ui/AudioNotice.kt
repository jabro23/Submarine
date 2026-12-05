package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.os.Build
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.media.MediaMetadata
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.offset
import kotlin.math.roundToInt
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import app.submarine.R
import app.submarine.core.Attachment
import app.submarine.core.OriginCaption

internal val LocalAudioChat=compositionLocalOf<String?> { null }

internal class PlayerObstacles {
    var edit by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    var draft by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    var reply by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    var videoOpen by mutableStateOf(false)
    var lastMessage by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    var viewport by mutableStateOf(androidx.compose.ui.geometry.Rect.Zero)
    var audioBounds by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    var queueBounds by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    var scrollBounds by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    var selectionBounds by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    var editAtTop by mutableStateOf(false)
}
internal val LocalPlayerObstacles=compositionLocalOf<PlayerObstacles?> { null }

@Composable internal fun ChatAudioMiniPlayer(atIncomingEnd:Boolean,lastBubble:androidx.compose.ui.geometry.Rect?=null) {
    var area by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
    var playerSize by remember { mutableStateOf(androidx.compose.ui.unit.IntSize.Zero) }
    val obstacles=LocalPlayerObstacles.current
    val density=androidx.compose.ui.platform.LocalDensity.current
    SideEffect { obstacles?.lastMessage=lastBubble }
    val gap=with(density) { 6.dp.toPx() }
    val topLimit=listOfNotNull(obstacles?.edit?.takeIf { obstacles.editAtTop },obstacles?.selectionBounds)
        .maxOfOrNull { it.bottom+gap } ?: area.top
    val lowerObstacles=listOfNotNull(obstacles?.edit?.takeUnless { obstacles.editAtTop },obstacles?.draft,obstacles?.reply)
    val bottomLimit=lowerObstacles.minOfOrNull { it.top-gap } ?: area.bottom
    val resting=androidx.compose.ui.geometry.Rect(area.left,minOf(area.bottom,bottomLimit)-playerSize.height,area.left+playerSize.width,minOf(area.bottom,bottomLimit))
    val targetTop=if(atIncomingEnd || lastBubble?.overlaps(resting)==true) topLimit else resting.top
    val playerTop by androidx.compose.animation.core.animateFloatAsState(
        targetValue=targetTop.coerceIn(area.top,maxOf(area.top,area.bottom-playerSize.height)),
        animationSpec=androidx.compose.animation.core.tween(260),label="Положение мини-плеера"
    )
    androidx.compose.foundation.layout.Box(
        Modifier.fillMaxSize().padding(start=12.dp,top=8.dp,bottom=8.dp).onGloballyPositioned { area=it.boundsInWindow(); obstacles?.viewport=area },
        contentAlignment=androidx.compose.ui.Alignment.TopStart
    ) { AudioMiniPlayer(Modifier.offset { androidx.compose.ui.unit.IntOffset(0,(playerTop-area.top).roundToInt()) }.onGloballyPositioned { playerSize=it.size; obstacles?.audioBounds=if(it.size.width>0 && it.size.height>0) it.boundsInWindow() else null }) }
}

@Composable internal fun AudioMiniPlayer(modifier:Modifier=Modifier) {
    AnimatedVisibility(SharedAudio.fileId!=null,modifier) {
        Surface(modifier=Modifier.cardBackdrop(24.dp),shape=CircleShape,color=frostedTint(MaterialTheme.colorScheme.floatingSurface),contentColor=MaterialTheme.colorScheme.onSurface,shadowElevation=6.dp) { Row {
            IconButton(onClick={SharedAudio.skip(-1)},enabled=SharedAudio.hasPrevious){Icon(Icons.Outlined.SkipPrevious,stringResource(LocalizedStrings.ui_previous_audio))}
            IconButton(onClick=SharedAudio::toggle,enabled=SharedAudio.ready){Icon(if(SharedAudio.playing) Icons.Outlined.Pause else Icons.Outlined.PlayArrow,if(SharedAudio.playing) stringResource(LocalizedStrings.ui_pause) else stringResource(LocalizedStrings.ui_reproduce))}
            IconButton(onClick={SharedAudio.skip(1)},enabled=SharedAudio.hasNext){Icon(Icons.Outlined.SkipNext,stringResource(LocalizedStrings.ui_the_next_audio))}
            IconButton(onClick=SharedAudio::close){Icon(Icons.Outlined.Close,stringResource(LocalizedStrings.ui_close_the_player))}
        } }
    }
}

class AudioNotice:BroadcastReceiver() {
    override fun onReceive(context:Context,intent:Intent) {
        if(intent.getStringExtra("track")!=SharedAudio.fileId)return
        when(intent.action){
            "previous" -> SharedAudio.skip(-1)
            "next" -> SharedAudio.skip(1)
            "rewind" -> SharedAudio.seekRelative(-10_000)
            "fastForward" -> SharedAudio.seekRelative(10_000)
            "pause" -> if(SharedAudio.playing) SharedAudio.toggle()
            "play" -> if(!SharedAudio.playing) SharedAudio.toggle()
            "close" -> SharedAudio.close()
        }
    }
    companion object {
        private const val ID=2005
        private const val SHADE_CONTROLS_ID=2006
        private const val ORIGIN_ID=2007
        private const val CHANNEL="audio_playback_controls"
        private var session:MediaSession?=null
        private val vivoDevice=Build.MANUFACTURER.equals("vivo",true) || Build.BRAND.equals("iQOO",true)
        val supportsOrigin=vivoDevice && Build.VERSION.SDK_INT>=36
        private var appVisible=false
        private var playingIsland: Notification.Builder? = null
        private var islandManager: NotificationManager? = null
        private var islandPower: android.os.PowerManager? = null
        private var lastSecond = -1
        private var islandTitle = ""
        private var countdown = false
        private fun secondsLeft(position:Int, duration:Int) =
            ((duration.toLong() - position).coerceAtLeast(0) + 999).div(1000).toInt()
        private fun clockText(seconds:Int) = "${seconds/60}:${(seconds%60).toString().padStart(2,'0')}"
        private fun trackTime(title:String, position:Int, duration:Int) =
            "${clockText(position.coerceIn(0,duration)/1000)} / ${clockText(duration/1000)} · $title"
        fun tickPlaybackTime(position:Int, duration:Int) {
            val notice = playingIsland ?: return
            val seconds = position / 1000
            if (seconds == lastSecond || islandPower?.isInteractive == false) return
            lastSecond = seconds
            if (countdown) notice.setContentTitle(clockText(secondsLeft(position,duration)))
            islandManager?.notify(ORIGIN_ID, notice.setContentText(trackTime(islandTitle,position,duration)).build())
        }
        fun visibility(visible:Boolean){
            if(appVisible==visible)return
            appVisible=visible
            SharedAudio.refreshNotice()
        }
        val visibilityObserver=object:androidx.lifecycle.DefaultLifecycleObserver {
            override fun onStart(owner:androidx.lifecycle.LifecycleOwner){visibility(true)}
            override fun onStop(owner:androidx.lifecycle.LifecycleOwner){visibility(false)}
        }
        private var cover:android.graphics.Bitmap?=null
        private fun playerCover(context:Context)=cover ?: android.graphics.Bitmap.createBitmap(192,192,android.graphics.Bitmap.Config.ARGB_8888).also { bitmap ->
            val logo=context.applicationInfo.loadIcon(context.packageManager).mutate()
            logo.setBounds(0,0,bitmap.width,bitmap.height)
            logo.draw(android.graphics.Canvas(bitmap))
            cover=bitmap
        }
        fun dismiss(context:Context){
            playingIsland=null
            islandManager=null
            session?.release()
            session=null
            context.getSystemService(NotificationManager::class.java).cancel(ID)
            context.getSystemService(NotificationManager::class.java).cancel(SHADE_CONTROLS_ID)
            context.getSystemService(NotificationManager::class.java).cancel(ORIGIN_ID)
        }
        private fun mediaSession(context:Context)=session ?: MediaSession(context,"Submarine Audio").apply {
            setCallback(object:MediaSession.Callback(){
                override fun onPlay(){if(!SharedAudio.playing) SharedAudio.toggle()}
                override fun onSeekTo(pos:Long){SharedAudio.seek(pos.coerceIn(0L,SharedAudio.duration.toLong()).toInt())}
                override fun onPause(){if(SharedAudio.playing) SharedAudio.toggle()}
                override fun onSkipToPrevious()=SharedAudio.skip(-1)
                override fun onSkipToNext()=SharedAudio.skip(1)
                override fun onStop()=SharedAudio.close()
                override fun onCustomAction(action:String,extras:android.os.Bundle?){if(action=="close") onStop()}
            })
            setSessionActivity(PendingIntent.getActivity(context,ID,Intent(context,app.submarine.MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE))
            isActive=true
        }.also {session=it}
        fun update(context:Context,file:Attachment?,originMode:Boolean,caption:OriginCaption) {
            playingIsland=null
            islandManager=null
            if(file==null || (Build.VERSION.SDK_INT>=33 && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED))return
            val manager=context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel(CHANNEL,"Управление воспроизведением",NotificationManager.IMPORTANCE_DEFAULT).apply {
                setSound(null,null);enableVibration(false)
            })
            val media=mediaSession(context)
            val title=if(file.mime=="audio/x-submarine-voice") "Голосовое сообщение" else file.name
            media.setMetadata(MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_MEDIA_ID,file.id)
                .putString(MediaMetadata.METADATA_KEY_TITLE,title)
                .putLong(MediaMetadata.METADATA_KEY_DURATION,SharedAudio.duration.toLong())
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART,playerCover(context)).build())
            var actions=PlaybackState.ACTION_STOP
            if(SharedAudio.ready) actions=actions or PlaybackState.ACTION_SEEK_TO
            if(SharedAudio.ready) actions=actions or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY
            if(SharedAudio.hasPrevious) actions=actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
            if(SharedAudio.hasNext) actions=actions or PlaybackState.ACTION_SKIP_TO_NEXT
            media.setPlaybackState(PlaybackState.Builder().setActions(actions)
                .setExtras(android.os.Bundle().apply {
                    putBoolean("android.media.playback.ALWAYS_RESERVE_SPACE_FOR.ACTION_SKIP_TO_PREVIOUS",true)
                    putBoolean("android.media.playback.ALWAYS_RESERVE_SPACE_FOR.ACTION_SKIP_TO_NEXT",true)
                })
                .addCustomAction("close","Закрыть плеер",R.drawable.ic_audio_close)
                .setState(when { !SharedAudio.ready -> PlaybackState.STATE_BUFFERING; SharedAudio.playing -> PlaybackState.STATE_PLAYING; else -> PlaybackState.STATE_PAUSED },
                    SharedAudio.position.toLong(),if(SharedAudio.playing) 1f else 0f).build())
            val builder=Notification.Builder(context,CHANNEL).setSmallIcon(R.drawable.ic_notification_submarine)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setGroup("submarine-audio-player")
                .setContentTitle(title)
                .setContentText(if(!SharedAudio.ready) "Загрузка…" else if(SharedAudio.playing) "Воспроизведение" else "На паузе")
                .setOnlyAlertOnce(true).setShowWhen(false).setOngoing(true).setVisibility(Notification.VISIBILITY_PRIVATE)
            val controls=android.widget.RemoteViews(context.packageName,R.layout.notification_audio)
            controls.setTextViewText(R.id.track_name,title)
            fun command(key:String):PendingIntent {
                val intent=Intent(context,AudioNotice::class.java).setAction(key).putExtra("track",file.id)
                return PendingIntent.getBroadcast(context,ID,intent,PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            fun button(view:Int,key:String,label:String,icon:Int,enabled:Boolean=true){
                controls.setImageViewResource(view,icon)
                controls.setContentDescription(view,label)
                controls.setBoolean(view,"setEnabled",enabled)
                controls.setInt(view,"setImageAlpha",if(enabled) 255 else 80)
                controls.setOnClickPendingIntent(view,command(key))
            }
            button(R.id.audio_previous,"previous","Назад",R.drawable.ic_audio_previous,SharedAudio.hasPrevious)
            if(SharedAudio.playing) button(R.id.audio_toggle,"pause","Пауза",R.drawable.ic_audio_pause)
            else button(R.id.audio_toggle,"play","Воспроизвести",R.drawable.ic_audio_play,SharedAudio.ready)
            button(R.id.audio_next,"next","Вперёд",R.drawable.ic_audio_next,SharedAudio.hasNext)
            button(R.id.audio_close,"close","Закрыть плеер",R.drawable.ic_audio_close)
            if(supportsOrigin && originMode) {
                if(appVisible || !SharedAudio.ready) {
                    manager.cancel(ORIGIN_ID)
                    manager.cancel(ID)
                    manager.cancel(SHADE_CONTROLS_ID)
                    return
                }
                val island=builder.setGroup(null).setContentIntent(command("close"))
                    .setLargeIcon(android.graphics.drawable.Icon.createWithResource(context,R.drawable.ic_audio_close))
                    .setSmallIcon(if(SharedAudio.playing) R.drawable.origin_levels_playing else R.drawable.origin_levels_paused)
                    .setContentTitle(when (caption) {
                        OriginCaption.APP_NAME -> "Submarine"
                        OriginCaption.NONE -> "\u00a0"
                        OriginCaption.REMAINING -> clockText(secondsLeft(SharedAudio.position,SharedAudio.duration))
                    })
                    .setContentText(trackTime(title,SharedAudio.position,SharedAudio.duration))
                    .addExtras(android.os.Bundle().apply {
                        putBoolean("android.requestPromotedOngoing",true)
                        putParcelable(Notification.EXTRA_MEDIA_SESSION, media.sessionToken)
                    })
                fun action(icon:Int,symbol:String,description:String,key:String) {
                    val label=android.text.SpannableString(symbol).apply {
                        setSpan(android.text.style.TtsSpan.TextBuilder(description).build(),0,length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                    island.addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(context,icon),label,command(key)).build())
                }
                action(R.drawable.ic_audio_previous,"❮❮","Предыдущий трек","previous")
                if(SharedAudio.playing) action(R.drawable.ic_audio_pause,"Ⅱ","Пауза","pause")
                else action(R.drawable.ic_audio_play,"▶︎","Воспроизвести","play")
                action(R.drawable.ic_audio_next,"❯❯","Следующий трек","next")

                val mediaNotice=Notification.Builder(context,CHANNEL)
                    .setSmallIcon(R.drawable.ic_notification_submarine).setContentTitle(title)
                    .setCategory(Notification.CATEGORY_TRANSPORT).setGroup("submarine-audio-player")
                    .setOnlyAlertOnce(true).setOngoing(true)
                    .setStyle(Notification.MediaStyle().setMediaSession(media.sessionToken))
                manager.notify(ID,mediaNotice.build())
                manager.cancel(SHADE_CONTROLS_ID)
                manager.notify(ORIGIN_ID,island.build())
                if (SharedAudio.playing) {
                    islandTitle=title
                    countdown=caption == OriginCaption.REMAINING
                    islandPower = context.applicationContext.getSystemService(android.os.PowerManager::class.java)
                    playingIsland=island
                    islandManager=manager
                    lastSecond=SharedAudio.position/1000
                }
                return
            }
            if(supportsOrigin) manager.cancel(ORIGIN_ID)
            if(vivoDevice){
                builder.setStyle(Notification.MediaStyle().setMediaSession(media.sessionToken))
                    .setLargeIcon(playerCover(context))
                // OriginOS moves the media notification out of the notification list.
                val shade=Notification.Builder(context,CHANNEL)
                    .setSmallIcon(R.drawable.ic_notification_submarine)
                    .setGroup("submarine-player-controls")
                    .setContentTitle(title).setContentIntent(media.controller.sessionActivity)
                    .setOnlyAlertOnce(true).setShowWhen(false).setOngoing(true)
                shade.setStyle(Notification.DecoratedCustomViewStyle()).setCustomContentView(controls).setCustomBigContentView(controls)
                manager.notify(SHADE_CONTROLS_ID,shade.build())
            } else {
                builder.setStyle(Notification.DecoratedCustomViewStyle()).setCustomContentView(controls).setCustomBigContentView(controls)
            }
            builder.setContentIntent(media.controller.sessionActivity)
            manager.notify(ID,builder.build())
        }
    }
}
