package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.graphics.Bitmap
import android.graphics.ImageDecoder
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
    var remove by remember {mutableStateOf<String?>(null)}
    var loading by remember {mutableStateOf(false)}
    val scroll=rememberLazyGridState()
    val hashes by produceState<List<String>?>(null,repo,revision) { value=repo.attachmentCache.savedGifs() }
    fun error() { android.widget.Toast.makeText(context,"GIF недоступна",android.widget.Toast.LENGTH_SHORT).show(); revision++ }
    when {
        hashes==null -> Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) { CircularProgressIndicator() }
        hashes.orEmpty().isEmpty() -> Box(Modifier.fillMaxSize().padding(20.dp),contentAlignment=Alignment.Center) { SettingsHint(stringResource(LocalizedStrings.ui_here_will_appear_gifs_which_you_saved)) }
        else -> LazyVerticalGrid(GridCells.Adaptive(88.dp),modifier=Modifier.fillMaxSize().verticalEdgeFade(scroll),state=scroll,
            contentPadding=PaddingValues(8.dp),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            items(hashes.orEmpty(),key={it}) { hash ->
                val bitmap by produceState<Bitmap?>(null,repo,hash) {
                    value=withContext(Dispatchers.IO) {
                        try {
                            val bytes=repo.attachmentCache.gifBytes(hash)
                            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder,info,_ ->
                                val scale=180f/maxOf(info.size.width,info.size.height).coerceAtLeast(180)
                                decoder.setTargetSize((info.size.width*scale).roundToInt().coerceAtLeast(1),
                                    (info.size.height*scale).roundToInt().coerceAtLeast(1))
                            }
                        } catch(e:CancellationException) { throw e } catch(_:Exception) { null }
                    }
                }
                SavedGifThumbnail(bitmap,Modifier.combinedClickable(onLongClickLabel="Удалить GIF",
                    onLongClick={remove=hash},onClickLabel="Прикрепить GIF",onClick={
                        if(!loading && currentPick!=null) scope.launch {
                            loading=true
                            try { val attachment=repo.attachSavedGif(hash); currentPick?.invoke(attachment) }
                            catch(e:CancellationException) {throw e} catch(_:Exception) {error()} finally { loading=false }
                        }
                    }))
            }
        }
    }
    remove?.let { hash -> FrostedAlertDialog(onDismissRequest={remove=null},title={Text(stringResource(LocalizedStrings.ui_remove_the_gifs_from_the_saved_ones))},
        text={Text(stringResource(LocalizedStrings.ui_in_the_correspondence_the_animation_will_remain))},confirmButton={TextButton(onClick={
            remove=null; scope.launch {
                try { repo.attachmentCache.removeGif(hash); revision++ }
                catch(e:CancellationException) {throw e} catch(_:Exception) {error()}
            }
        }){Text(stringResource(LocalizedStrings.ui_delete_2))}},dismissButton={TextButton(onClick={remove=null}){Text(stringResource(LocalizedStrings.ui_cancellation))}}) }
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
