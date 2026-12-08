package app.submarine.ui

import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.submarine.R
import app.submarine.data.Repository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun GifLibrarySettings(repo:Repository) {
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var counts by remember(repo) { mutableStateOf<Pair<Int,Long>?>(null) }
    var revision by remember(repo) { mutableIntStateOf(0) }
    var progress by remember { mutableStateOf<Pair<Int,Int>?>(null) }
    var active by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    LaunchedEffect(repo,revision) { counts=repo.attachmentCache.gifLibrarySize() }
    fun transfer(uri:Uri,importing:Boolean) {
        if(active) return
        active=true
        notice=""
        scope.launch {
            try {
                val update:suspend (Int,Int)->Unit={ done,total ->
                    withContext(Dispatchers.Main.immediate) { progress=done to total }
                }
                if(importing) {
                    val added=withContext(Dispatchers.IO) {
                        checkNotNull(context.contentResolver.openInputStream(uri)).use {
                            repo.attachmentCache.importGifLibrary(it,update)
                        }
                    }
                    notice=context.getString(R.string.gif_library_imported,added)
                    revision++
                } else {
                    withContext(Dispatchers.IO) {
                        checkNotNull(context.contentResolver.openOutputStream(uri,"wt")).use {
                            repo.attachmentCache.exportGifLibrary(it,update)
                        }
                    }
                    notice=context.getString(R.string.gif_library_exported)
                }
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) {
                notice=context.getString(if(importing) R.string.gif_library_import_error else R.string.gif_library_export_error)
                revision++
            } finally { active=false; progress=null }
        }
    }
    val export=rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) {
        if(it!=null) transfer(it,false)
    }
    val importPicker=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) {
        if(it!=null) transfer(it,true)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal=16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        counts?.let { (count,bytes) ->
            Text(stringResource(R.string.gif_library_size,count,Formatter.formatFileSize(context,bytes)),
                style=MaterialTheme.typography.bodyMedium)
        }
        FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            FilledTonalButton(onClick={ importPicker.launch(arrayOf("application/zip","application/octet-stream")) },enabled=!active) {
                Text(stringResource(R.string.gif_library_import))
            }
            FilledTonalButton(onClick={ export.launch("submarine-gif-library.zip") },enabled=!active && (counts?.first ?: 0)>0) {
                Text(stringResource(R.string.gif_library_export))
            }
        }
        AnimatedVisibility(active) {
            val status=progress
            if(status==null || status.second==0) LinearProgressIndicator(Modifier.fillMaxWidth())
            else Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                LinearProgressIndicator(progress={ status.first.toFloat()/status.second },modifier=Modifier.fillMaxWidth())
                Text(stringResource(R.string.gif_library_progress,status.first,status.second),style=MaterialTheme.typography.bodySmall)
            }
        }
        AnimatedVisibility(notice.isNotEmpty()) { Text(notice,style=MaterialTheme.typography.bodySmall) }
    }
}
