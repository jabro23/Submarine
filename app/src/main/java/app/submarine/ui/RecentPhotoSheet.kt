package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Description
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.draw.clip
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import app.submarine.net.ProbeResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable fun NetworkStatusRow(label: String,result: ProbeResult?) {
    Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(9.dp).background(if(result == null) Color.Gray else if(result.available) Color(0xFF56C98B) else Color(0xFFEF6B73),CircleShape))
        Text(label,Modifier.weight(1f),style = MaterialTheme.typography.bodySmall)
        val value=when { result == null -> "…"; result.timeout -> "TIMEOUT"; result.elapsedMs != null -> stringResource(LocalizedStrings.ui_1_s_ms, result.elapsedMs); else -> stringResource(LocalizedStrings.ui_no_no) }
        androidx.compose.animation.Crossfade(value,Modifier.width(72.dp),label="Network probe result") { status ->
            Text(status,maxLines=1,softWrap=false,textAlign=androidx.compose.ui.text.style.TextAlign.End,
                modifier=Modifier.fillMaxWidth(),style=MaterialTheme.typography.labelSmall)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun RecentPhotoSheet(busy: Boolean,onDismiss: ()->Unit,onSelect: (List<Uri>)->Unit,onDocuments: ()->Unit,onSystemPicker: ()->Unit,
    onLarge: (()->Unit)? = null,scrolledBackdrop:ScrolledBackdrop?=null) {
    val context = LocalContext.current
    val camera=rememberAttachmentCamera(onSelect)
    val gridScroll = rememberLazyGridState()
    val permissions = remember { if(Build.VERSION.SDK_INT >= 34) arrayOf(Manifest.permission.READ_MEDIA_IMAGES,Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) else if(Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_IMAGES) else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE) }
    var permissionVersion by remember { mutableIntStateOf(0) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionVersion++ }
    var selected by remember { mutableStateOf<List<Uri>>(emptyList()) }
    val allowed = permissions.any { ContextCompat.checkSelfPermission(context,it) == PackageManager.PERMISSION_GRANTED }
    var loading by remember { mutableStateOf(true) }
    var failure by remember { mutableStateOf(false) }
    val photos by produceState<List<Uri>>(emptyList(),permissionVersion,allowed) {
        loading = true; failure = false
        value = if(!allowed) emptyList() else withContext(Dispatchers.IO) {
            try {
                val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                context.contentResolver.query(collection,arrayOf(MediaStore.Images.Media._ID),null,null,"${MediaStore.Images.Media.DATE_ADDED} DESC")?.use { cursor ->
                    buildList { while(size < 180 && cursor.moveToNext()) add(ContentUris.withAppendedId(collection,cursor.getLong(0))) }
                } ?: emptyList()
            } catch(_: Exception) { failure = true; emptyList() }
        }
        loading = false
    }
    LaunchedEffect(Unit) { if(!allowed) permission.launch(permissions) }
    RecentPhotoPanel(onDismiss = { if (!busy) onDismiss() }, scrolledBackdrop = scrolledBackdrop) {
        Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) { BottomSheetDefaults.DragHandle() }
        LazyVerticalGrid(
            columns = GridCells.Fixed(3), state = gridScroll,
            modifier = Modifier.fillMaxWidth().weight(1f).scrollDecoration(gridScroll),
            horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            item(key="heading",span={ GridItemSpan(maxLineSpan) }) {
                Text(stringResource(LocalizedStrings.ui_the_latest_photos),Modifier.fillMaxWidth().padding(bottom=8.dp),style=MaterialTheme.typography.titleLarge)
            }
            item(key="files",span={ GridItemSpan(maxLineSpan) }) {
                AttachmentActions(busy,onDocuments,onLarge)
            }
            if(busy || loading) item(span={ GridItemSpan(maxLineSpan) }) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            if(!loading && photos.isEmpty()) item(span={ GridItemSpan(maxLineSpan) }) {
                Text(if(!allowed) stringResource(LocalizedStrings.ui_allow_access_to_photos_or_open_a) else if(failure) stringResource(LocalizedStrings.ui_i_couldn_t_upload_the_photos_you) else stringResource(LocalizedStrings.ui_there_are_no_photos_available),Modifier.padding(vertical=16.dp),style=MaterialTheme.typography.bodyMedium)
            }
            item(key="camera") {
                Surface(onClick=camera,enabled=!busy,shape=RoundedCornerShape(14.dp),
                    modifier=Modifier.aspectRatio(1f),color=MaterialTheme.colorScheme.primaryContainer) {
                    Box(contentAlignment=Alignment.Center) { Icon(Icons.Outlined.PhotoCamera,"Снять фото",Modifier.size(30.dp)) }
                }
            }
            items(photos,key = { it.toString() }) { uri ->
                val thumbnail by produceState<android.graphics.Bitmap?>(null,uri) { value = withContext(Dispatchers.IO) { runCatching { if(android.os.Build.VERSION.SDK_INT>=29) context.contentResolver.loadThumbnail(uri,Size(240,240),null) else app.submarine.data.legacyBitmap(context.contentResolver,uri,240) }.getOrNull() } }
                Box(Modifier.aspectRatio(1f).clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.surfaceVariant).clickable(enabled = !busy) { selected = if(uri in selected) selected-uri else if(selected.size < 10) selected+uri else selected }) {
                    thumbnail?.let { Image(it.asImageBitmap(),"Фото",Modifier.fillMaxSize(),contentScale = ContentScale.Crop) }
                    Surface(Modifier.align(Alignment.TopEnd).padding(6.dp).size(26.dp),shape = CircleShape,color = if(uri in selected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.4f)) {
                        Box(contentAlignment = Alignment.Center) { Text(if(uri in selected) "${selected.indexOf(uri)+1}" else "",color = Color.White) }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 12.dp),verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onSystemPicker,enabled = !busy) { Text(stringResource(LocalizedStrings.ui_gallery)) }
            Spacer(Modifier.weight(1f))
            Button(onClick = { onSelect(selected) },enabled = !busy && selected.isNotEmpty()) { Text(stringResource(LocalizedStrings.ui_attach_1_s_10, selected.size)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RecentPhotoPanel(
    onDismiss: () -> Unit,
    scrolledBackdrop: ScrolledBackdrop?,
    content: @Composable ColumnScope.() -> Unit
) {
    val backdrop = scrolledBackdrop.takeIf { LocalPopupGlassSource.current == app.submarine.core.PopupGlassSource.SCREEN }
    val shape = BottomSheetDefaults.ExpandedShape
    val color = BottomSheetDefaults.ContainerColor
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        shape = shape,
        containerColor = Color.Transparent,
        dragHandle = null,
        // Keep the system bar outside interactive content but inside the single panel surface.
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) }
    ) {
        CompositionLocalProvider(LocalCardBackdrop provides null) {
            Surface(
                modifier = Modifier.fillMaxWidth().cardBackdrop(shape, scroll = backdrop, minimumBlur = 13.dp),
                shape = shape,
                color = if (backdrop == null) color else color.copy(alpha = .88f)
            ) {
                Column(
                    Modifier.fillMaxWidth().fillMaxHeight(.85f).navigationBarsPadding().padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    content = content
                )
            }
        }
    }
}


@Composable private fun AttachmentActions(busy:Boolean,documents:()->Unit,large:(()->Unit)?) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(bottom=10.dp)) {
        val measurer=rememberTextMeasurer()
        val title=MaterialTheme.typography.titleSmall
        val caption=MaterialTheme.typography.bodySmall
        val limit=androidx.compose.ui.res.stringResource(app.submarine.R.string.ui_attachment_size_limit,app.submarine.core.MAX_ATTACHMENT_MIB)
        val textWidth=remember(measurer,title,caption,limit) {
            maxOf(measurer.measure("Документ",title).size.width,measurer.measure("Большой файл",title).size.width,
                measurer.measure("Через Яндекс Диск",caption).size.width,measurer.measure(limit,caption).size.width)
        }
        val tileWidth=with(LocalDensity.current) {textWidth.toDp()}+52.dp
        if(large!=null && maxWidth>=tileWidth*2+8.dp) {
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                FileChoice(Icons.Outlined.Description,"Документ",limit,!busy,documents,Modifier.weight(1f))
                FileChoice(Icons.Outlined.CloudUpload,"Большой файл","Через Яндекс Диск",!busy,large,Modifier.weight(1f))
            }
        } else Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
            FileChoice(Icons.Outlined.Description,"Документ",limit,!busy,documents,Modifier.fillMaxWidth())
            if(large!=null) FileChoice(Icons.Outlined.CloudUpload,"Большой файл","Через Яндекс Диск",!busy,large,Modifier.fillMaxWidth())
        }
    }
}

@Composable private fun FileChoice(icon:ImageVector,title:String,detail:String,enabled:Boolean,onClick:()->Unit,modifier:Modifier) {
    Surface(onClick=onClick,enabled=enabled,modifier=modifier,shape=RoundedCornerShape(16.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.padding(horizontal=12.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Icon(icon,null,Modifier.size(20.dp),tint=MaterialTheme.colorScheme.primary)
            Column {
                Text(title,style=MaterialTheme.typography.titleSmall)
                Text(detail,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
