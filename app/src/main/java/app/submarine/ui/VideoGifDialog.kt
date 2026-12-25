package app.submarine.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.os.Build
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.format.Formatter
import android.widget.ImageView
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.submarine.core.MAX_ATTACHMENT
import app.submarine.data.Repository
import app.submarine.data.VideoGifEncoder
import kotlinx.coroutines.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal data class GifVideoInfo(val durationMs:Long,val width:Int,val height:Int)
internal enum class GifQuality(val label:String,val fps:Int,val colors:Int) {
    LOW("Экономное",8,6), MEDIUM("Среднее",12,7), HIGH("Высокое",16,8)
}
internal data class GifConversion(val startMs:Long,val durationMs:Long,val resolution:Int,val quality:GifQuality)

internal suspend fun videoInfo(context:Context,uri:Uri):GifVideoInfo=withContext(Dispatchers.IO) {
    app.submarine.data.withRetriever { retriever ->
        retriever.setDataSource(context,uri)
        fun number(key:Int)=retriever.extractMetadata(key)?.toLongOrNull() ?: 0L
        val duration=number(MediaMetadataRetriever.METADATA_KEY_DURATION)
        val width=number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt()
        val height=number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt()
        val rotate=number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)%180!=0L
        require(duration>0 && width>0 && height>0)
        GifVideoInfo(duration,if(rotate) height else width,if(rotate) width else height)
    }
}

private fun gifSize(width:Int,height:Int,resolution:Int):Pair<Int,Int> {
    val scale=minOf(1f,resolution.toFloat()/maxOf(width,height))
    return (width*scale).roundToInt().coerceAtLeast(1) to (height*scale).roundToInt().coerceAtLeast(1)
}

internal suspend fun convertVideo(context:Context,uri:Uri,info:GifVideoInfo,options:GifConversion,
    progress:suspend (Float)->Unit):ByteArray=withContext(Dispatchers.IO) {
    val output=ByteArrayOutputStream()
    val duration=options.durationMs.coerceIn(1,info.durationMs-options.startMs)
    val frames=((duration*options.quality.fps+999)/1000).toInt().coerceAtLeast(1)
    val totalCentiseconds=((duration+5)/10).toInt().coerceAtLeast(frames)
    app.submarine.data.withRetriever { retriever ->
        retriever.setDataSource(context,uri)
        val (requestedWidth,requestedHeight)=gifSize(info.width,info.height,options.resolution)
        val bitmapParams=if(Build.VERSION.SDK_INT>=30) MediaMetadataRetriever.BitmapParams().apply {
            preferredConfig=Bitmap.Config.ARGB_8888
        } else null
        var encoder:VideoGifEncoder?=null
        var width=0
        var height=0
        for(index in 0 until frames) {
            ensureActive()
            val timestamp=options.startMs+index*duration/frames
            val source=checkNotNull(if(Build.VERSION.SDK_INT>=30 && bitmapParams!=null)
                retriever.getScaledFrameAtTime(timestamp*1000,MediaMetadataRetriever.OPTION_CLOSEST,
                    requestedWidth,requestedHeight,bitmapParams)
            else app.submarine.data.scaledFrame(retriever,timestamp*1000,MediaMetadataRetriever.OPTION_CLOSEST,
                requestedWidth,requestedHeight))
            try {
                if(encoder==null) {
                    val size=gifSize(source.width,source.height,options.resolution)
                    width=size.first; height=size.second
                    encoder=VideoGifEncoder(width,height,options.quality.colors,output)
                }
                val scaled=if(source.width==width && source.height==height) source else Bitmap.createScaledBitmap(source,width,height,true)
                try {
                    val pixels=IntArray(width*height)
                    scaled.getPixels(pixels,0,width,0,0,width,height)
                    val delay=(index+1)*totalCentiseconds/frames-index*totalCentiseconds/frames
                    checkNotNull(encoder).frame(pixels,delay)
                } finally { if(scaled!==source) scaled.recycle() }
            } finally { source.recycle() }
            require(output.size()<=MAX_ATTACHMENT-1) { "GIF превышает 20 МБ. Уменьшите разрешение или длительность." }
            progress((index+1).toFloat()/frames)
        }
        checkNotNull(encoder).finish()
    }
    output.toByteArray()
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun VideoGifDialog(repo:Repository,uri:Uri,close:()->Unit,saved:()->Unit) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var info by remember(uri) { mutableStateOf<GifVideoInfo?>(null) }
    var error by remember(uri) { mutableStateOf("") }
    var start by remember(uri) { mutableFloatStateOf(0f) }
    var duration by remember(uri) { mutableFloatStateOf(3f) }
    var resolution by remember(uri) { mutableIntStateOf(360) }
    var quality by remember(uri) { mutableStateOf(GifQuality.MEDIUM) }
    var result by remember(uri) { mutableStateOf<ByteArray?>(null) }
    var preview by remember(uri) { mutableStateOf<Drawable?>(null) }
    var previewLaidOut by remember(uri) { mutableStateOf(false) }
    val scroll=rememberScrollState()
    var progress by remember(uri) { mutableStateOf<Float?>(null) }
    var job by remember(uri) { mutableStateOf<Job?>(null) }
    LaunchedEffect(uri) {
        try {
            val metadata=videoInfo(context,uri)
            info=metadata
            duration=minOf(5f,metadata.durationMs/1000f)
        } catch(e:CancellationException) { throw e } catch(_:Exception) { error="Не удалось открыть видео." }
    }
    fun invalidate() { result=null; preview=null; previewLaidOut=false; error="" }
    LaunchedEffect(preview,previewLaidOut) {
        if(preview!=null && previewLaidOut) {
            scroll.animateScrollTo(scroll.maxValue,tween(380))
        }
    }
    FrostedAlertDialog(onDismissRequest={job?.cancel();close()},title={Text("GIF из видео")},
        text={
            Column(Modifier.fillMaxWidth().heightIn(max=490.dp).verticalEdgeFade(scroll).verticalScroll(scroll),
                verticalArrangement=Arrangement.spacedBy(9.dp)) {
                val metadata=info
                if(metadata==null && error.isBlank()) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                if(metadata!=null) {
                    val maxSeconds=metadata.durationMs/1000f
                    val maxDuration=minOf(30f,maxSeconds-start).coerceAtLeast(.1f)
                    Text("Начало  %.1f с".format(start))
                    Slider(start,{start=it;duration=duration.coerceAtMost(maxSeconds-start); invalidate()},
                        valueRange=0f..(maxSeconds-minOf(.5f,maxSeconds)).coerceAtLeast(.01f),enabled=job==null && maxSeconds>.5f)
                    Text("Длительность  %.1f с".format(duration))
                    Slider(duration.coerceIn(minOf(.5f,maxDuration),maxDuration),{duration=it;invalidate()},
                        valueRange=minOf(.5f,maxDuration)..maxDuration.coerceAtLeast(.51f),enabled=job==null && maxDuration>.5f)
                    Text("Разрешение")
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        for(size in listOf(240,360,480,640)) FilterChip(resolution==size,{resolution=size;invalidate()},label={Text("$size px")},enabled=job==null)
                    }
                    Text("Качество")
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        for(value in GifQuality.entries) FilterChip(quality==value,{quality=value;invalidate()},label={Text(value.label)},enabled=job==null)
                    }
                    val (width,height)=gifSize(metadata.width,metadata.height,resolution)
                    val estimate=(width.toLong()*height*duration*quality.fps*.36).toLong().coerceAtLeast(1024L)
                    Text("${width} × ${height} · ${quality.fps} кадр/с · около ${Formatter.formatFileSize(context,estimate)}",style=MaterialTheme.typography.bodySmall)
                    val fraction=progress
                    if(fraction!=null) {
                        Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                            Text(if(fraction<1f) "Создаём GIF… ${(fraction*100).roundToInt()}%"
                                else "Подготавливаем предпросмотр…",style=MaterialTheme.typography.bodyMedium)
                            if(fraction<1f) LinearProgressIndicator(progress={fraction},modifier=Modifier.fillMaxWidth(),drawStopIndicator={})
                            else LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                    } else FilledTonalButton(onClick={
                        invalidate()
                        val options=GifConversion((start*1000).toLong().coerceAtMost(metadata.durationMs-1),
                            (duration*1000).toLong().coerceAtLeast(1),resolution,quality)
                        progress=0f
                        job=scope.launch {
                            try {
                                val bytes=convertVideo(context,uri,metadata,options) { value ->
                                    withContext(Dispatchers.Main.immediate) { progress=value }
                                }
                                val image=withContext(Dispatchers.IO) {
                                    if(android.os.Build.VERSION.SDK_INT < 28) android.graphics.drawable.BitmapDrawable(context.resources,app.submarine.data.legacyBitmap(bytes,720)) else ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))
                                }
                                preview=image
                                result=bytes
                            } catch(e:CancellationException) { throw e }
                            catch(e:Exception) { error=e.message?.takeIf { it.startsWith("GIF") } ?: "Не удалось создать GIF." }
                            finally { progress=null;job=null }
                        }
                    },enabled=job==null,modifier=Modifier.fillMaxWidth(),colors=popupButtonColors()) {Text(if(result==null) "Предпросмотр" else "Создать заново")}
                    val image=preview
                    val bytes=result
                    if(image!=null && bytes!=null) {
                        Column(Modifier.fillMaxWidth().onGloballyPositioned { previewLaidOut=true },
                            verticalArrangement=Arrangement.spacedBy(8.dp)) {
                            AndroidView(factory={ImageView(it).apply { scaleType=ImageView.ScaleType.FIT_CENTER }},
                                update={view -> if(view.drawable!==image){
                                    (view.drawable as? Animatable)?.stop()
                                    view.setImageDrawable(image);(image as? Animatable)?.start()
                                }},
                                onRelease={ (it.drawable as? Animatable)?.stop();it.setImageDrawable(null) },
                                modifier=Modifier.fillMaxWidth().height(170.dp))
                            Text("Размер ${Formatter.formatFileSize(context,bytes.size.toLong())}",style=MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                if(error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
            }
        },confirmButton={ Button(onClick={
            val bytes=result ?: return@Button
            job=scope.launch {
                try { repo.attachmentCache.saveGif(bytes); saved(); close() }
                catch(e:CancellationException) { throw e } catch(_:Exception) { error="Не удалось сохранить GIF." }
                finally { job=null }
            }
        },enabled=result!=null && job==null) {Text("Сохранить")} },
        dismissButton={FilledTonalButton(onClick={job?.cancel();close()}) {Text("Отмена")}})
}
