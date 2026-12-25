package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import app.submarine.core.MAX_ATTACHMENT
import java.io.ByteArrayOutputStream
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable
import android.graphics.drawable.Drawable
import android.widget.ImageView
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.submarine.core.Attachment
import app.submarine.data.Repository
import java.nio.ByteBuffer
import kotlinx.coroutines.*
import kotlin.math.roundToInt

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun SavedGifGrid(repo:Repository,onPick:((Attachment)->Unit)?) {
    val scope=rememberCoroutineScope()
    val context=LocalContext.current
    val currentPick by rememberUpdatedState(onPick)
    var revision by remember { mutableIntStateOf(0) }
    var preview by remember {mutableStateOf<String?>(null)}
    var loading by remember {mutableStateOf(false)}
    var adding by remember {mutableStateOf(false)}
    var video by remember {mutableStateOf<Uri?>(null)}
    val gifPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if(uri!=null && !loading) scope.launch {
            loading=true
            try {
                val bytes=withContext(Dispatchers.IO) {
                    checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
                        val output=ByteArrayOutputStream()
                        val buffer=ByteArray(16*1024)
                        while(true) {
                            ensureActive()
                            val count=input.read(buffer)
                            if(count<0) break
                            require(output.size()+count<=MAX_ATTACHMENT)
                            output.write(buffer,0,count)
                        }
                        output.toByteArray()
                    }
                }
                repo.attachmentCache.saveGif(bytes);revision++
            } catch(e:CancellationException) {throw e} catch(_:Exception) {
                android.widget.Toast.makeText(context,"Не удалось добавить GIF",android.widget.Toast.LENGTH_SHORT).show()
            } finally {loading=false}
        }
    }
    val videoPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { video=it }
    val scroll=rememberLazyGridState()
    val hashes by produceState<List<String>?>(null,repo,revision) { value=repo.attachmentCache.savedGifs() }
    fun error() { android.widget.Toast.makeText(context,"GIF недоступна",android.widget.Toast.LENGTH_SHORT).show(); revision++ }
    Column(Modifier.fillMaxSize()) {
        FilledTonalButton(onClick={adding=true},enabled=!loading,modifier=Modifier.fillMaxWidth().padding(horizontal=8.dp,vertical=3.dp),
            colors=popupButtonColors()) { Text("Добавить GIF") }
        if(loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        Box(Modifier.weight(1f).fillMaxWidth()) {
    when {
        hashes==null -> Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) { CircularProgressIndicator() }
        hashes.orEmpty().isEmpty() -> Box(Modifier.fillMaxSize().padding(20.dp),contentAlignment=Alignment.Center) {
            Text(stringResource(LocalizedStrings.ui_here_will_appear_gifs_which_you_saved),
                style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign=androidx.compose.ui.text.style.TextAlign.Center)
        }
        else -> LazyVerticalGrid(GridCells.Adaptive(88.dp),modifier=Modifier.fillMaxSize().verticalEdgeFade(scroll),state=scroll,
            contentPadding=PaddingValues(8.dp),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            items(hashes.orEmpty(),key={it}) { hash ->
                val bitmap by produceState<Bitmap?>(repo.attachmentCache.peekLibraryPoster(hash),repo,hash) {
                    value=try { repo.attachmentCache.gifLibraryPoster(hash) }
                    catch(e:CancellationException) { throw e } catch(_:Exception) { null }
                }
                SavedGifThumbnail(bitmap,Modifier.combinedClickable(onLongClickLabel=stringResource(LocalizedStrings.saved_gif_preview),
                    onLongClick={preview=hash},onClickLabel=stringResource(LocalizedStrings.ui_attach_the_file),onClick={
                        if(currentPick==null) preview=hash
                        else if(!loading) scope.launch {
                            loading=true
                            try { val attachment=repo.attachSavedGif(hash); currentPick?.invoke(attachment) }
                            catch(e:CancellationException) {throw e} catch(_:Exception) {error()} finally { loading=false }
                        }
                    }))
            }
        }
    }
        }
    }
    if(adding) FrostedAlertDialog(onDismissRequest={adding=false},title={Text("Добавить GIF")},text={
        Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick={adding=false;gifPicker.launch(arrayOf("image/gif"))},modifier=Modifier.fillMaxWidth(),colors=popupButtonColors()) { Text("Выбрать готовую GIF") }
            Button(onClick={adding=false;videoPicker.launch(arrayOf("video/*"))},modifier=Modifier.fillMaxWidth()) { Text("Создать из видео") }
        }
    },confirmButton={
        OutlinedButton(onClick={adding=false},colors=ButtonDefaults.outlinedButtonColors(
            containerColor=MaterialTheme.colorScheme.surfaceContainerLow)) {Text("Закрыть")}
    })
    video?.let { uri -> VideoGifDialog(repo,uri,close={video=null},saved={revision++}) }
    preview?.let { hash ->
        SavedGifPreview(repo,hash,close={preview=null},remove={
            scope.launch {
                try { repo.attachmentCache.removeGif(hash); revision++ }
                catch(e:CancellationException) {throw e} catch(_:Exception) {error()}
            }
        })
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun SavedGifPreview(repo:Repository,hash:String,close:()->Unit,remove:()->Unit) {
    val context=LocalContext.current
    var failed by remember(hash) { mutableStateOf(false) }
    val drawable by produceState<Drawable?>(null,repo,hash) {
        try {
            value=withContext(Dispatchers.IO) {
                val data=repo.attachmentCache.gifBytes(hash)
                if(android.os.Build.VERSION.SDK_INT < 28) android.graphics.drawable.BitmapDrawable(context.resources,app.submarine.data.legacyBitmap(data,640)) else ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(data))) { decoder,info,_ ->
                    val factor=minOf(1f,640f/maxOf(info.size.width,info.size.height))
                    decoder.setTargetSize((info.size.width*factor).roundToInt().coerceAtLeast(1),
                        (info.size.height*factor).roundToInt().coerceAtLeast(1))
                }
            }
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) { failed=true }
    }
    MediaDialogWithAction(close,blurBehind=false) { interactive,dismiss ->
        val shape=RoundedCornerShape(24.dp)
        Surface(Modifier.padding(20.dp).widthIn(max=420.dp).popupBackdrop(shape,minimumBlur=10.dp),
            shape=shape,color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh,.9f)) {
            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Text(stringResource(LocalizedStrings.saved_gif_preview),Modifier.fillMaxWidth(),
                    textAlign=androidx.compose.ui.text.style.TextAlign.Center,style=MaterialTheme.typography.titleLarge)
                Box(Modifier.fillMaxWidth().height(220.dp),contentAlignment=Alignment.Center) {
                    val image=drawable
                    if(image!=null) {
                        AndroidView(factory={ImageView(it).apply { scaleType=ImageView.ScaleType.FIT_CENTER }},
                            update={ view ->
                                if(view.drawable!==image) { view.setImageDrawable(image); (image as? Animatable)?.start() }
                            },onRelease={ (it.drawable as? Animatable)?.stop(); it.setImageDrawable(null) },
                            modifier=Modifier.fillMaxSize())
                    } else if(failed) Text(stringResource(LocalizedStrings.gif_library_unavailable))
                    else CircularProgressIndicator()
                }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick={dismiss(null)},enabled=interactive,modifier=Modifier.weight(1f)) { Text(stringResource(LocalizedStrings.ui_close)) }
                    Button(onClick={dismiss(remove)},enabled=interactive,modifier=Modifier.weight(1f),colors=ButtonDefaults.buttonColors(
                        containerColor=MaterialTheme.colorScheme.error,contentColor=MaterialTheme.colorScheme.onError)) {
                        Text(stringResource(LocalizedStrings.ui_delete_2))
                    }
                }
            }
        }
    }
}

@Composable internal fun SavedGifThumbnail(bitmap:Bitmap?,modifier:Modifier=Modifier) {
    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(14.dp))
        .background(MaterialTheme.colorScheme.surfaceVariant).then(modifier),contentAlignment=Alignment.Center) {
        Crossfade(bitmap,modifier=Modifier.fillMaxSize(),animationSpec=tween(190),label="savedGifThumbnail") { image ->
            if(image==null) Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) { Text("GIF") }
            else Image(image.asImageBitmap(),stringResource(LocalizedStrings.saved_gif_preview),
                Modifier.fillMaxSize(),contentScale=ContentScale.Fit)
        }
    }
}
