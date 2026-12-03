package app.submarine.ui

import android.graphics.ImageDecoder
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

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun SavedGifGrid(repo:Repository,onPick:((Attachment)->Unit)?) {
    val scope=rememberCoroutineScope()
    val context=LocalContext.current
    val currentPick by rememberUpdatedState(onPick)
    var revision by remember { mutableIntStateOf(0) }
    var remove by remember {mutableStateOf<String?>(null)}
    var loading by remember {mutableStateOf(false)}
    val hashes by produceState<List<String>?>(null,repo,revision) { value=repo.attachmentCache.savedGifs() }
    fun error() { android.widget.Toast.makeText(context,"GIF недоступна",android.widget.Toast.LENGTH_SHORT).show(); revision++ }
    when {
        hashes==null -> Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center) { CircularProgressIndicator() }
        hashes.orEmpty().isEmpty() -> Box(Modifier.fillMaxSize().padding(20.dp),contentAlignment=Alignment.Center) { SettingsHint("Здесь появятся GIF, которые вы сохранили в кэш из переписки.") }
        else -> LazyVerticalGrid(GridCells.Adaptive(88.dp),contentPadding=PaddingValues(8.dp),horizontalArrangement=Arrangement.spacedBy(6.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            items(hashes.orEmpty(),key={it}) { hash ->
                val bitmap by produceState<android.graphics.Bitmap?>(null,hash) {
                    value=withContext(Dispatchers.IO) {
                        try {
                            val bytes=repo.attachmentCache.gifBytes(hash)
                            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder,info,_ ->
                                decoder.setTargetSampleSize((maxOf(info.size.width,info.size.height)/180).coerceAtLeast(1))
                            }
                        } catch(e:CancellationException) { throw e } catch(_:Exception) { null }
                    }
                }
                Box(Modifier.fillMaxWidth().heightIn(max=220.dp).aspectRatio(bitmap?.let { it.width.toFloat()/it.height.coerceAtLeast(1) } ?: 1f).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceVariant)
                    .combinedClickable(onLongClickLabel="Удалить GIF",onLongClick={remove=hash},onClickLabel="Прикрепить GIF",onClick={
                        if(!loading && currentPick!=null) scope.launch {
                            loading=true
                            try { val attachment=repo.attachSavedGif(hash); currentPick?.invoke(attachment) }
                            catch(e:CancellationException) {throw e} catch(_:Exception) {error()} finally { loading=false }
                        }
                    }),contentAlignment=Alignment.Center) {
                    bitmap?.let { Image(it.asImageBitmap(),"Сохранённая GIF",Modifier.fillMaxSize(),contentScale=ContentScale.Fit) } ?: Text("GIF")
                }
            }
        }
    }
    remove?.let { hash -> FrostedAlertDialog(onDismissRequest={remove=null},title={Text("Удалить GIF из сохранённых?")},
        text={Text("В переписке анимация останется.")},confirmButton={TextButton(onClick={
            remove=null; scope.launch {
                try { repo.attachmentCache.removeGif(hash); revision++ }
                catch(e:CancellationException) {throw e} catch(_:Exception) {error()}
            }
        }){Text("Удалить")}},dismissButton={TextButton(onClick={remove=null}){Text("Отмена")}}) }
}
