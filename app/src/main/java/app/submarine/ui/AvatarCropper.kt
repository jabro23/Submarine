package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.*

@Composable fun AvatarCropper(uri: Uri,onDismiss: ()->Unit,onCrop: (Bitmap)->Unit) {
    val context = LocalContext.current
    var error by remember(uri) { mutableStateOf<String?>(null) }
    val bitmap by produceState<Bitmap?>(null,uri) {
        try {
            value = withContext(Dispatchers.IO) {
                if(android.os.Build.VERSION.SDK_INT < 28) app.submarine.data.legacyBitmap(context.contentResolver,uri, 1536) else ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver,uri)) { decoder,info,_ ->
                    val scale = minOf(1f,1536f/maxOf(info.size.width,info.size.height))
                    decoder.setTargetSize(maxOf(1,(info.size.width*scale).toInt()),maxOf(1,(info.size.height*scale).toInt()))
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }.also { it.density = Bitmap.DENSITY_NONE }
            }
        } catch(e: CancellationException) { throw e } catch(_: Exception) { error = "Не удалось открыть фото. Выберите другое изображение." }
    }
    var cropView by remember { mutableStateOf<ZoomImageView?>(null) }
    Dialog(onDismissRequest = onDismiss,properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxWidth().padding(20.dp),shape = RoundedCornerShape(28.dp)) {
            Column(Modifier.padding(20.dp),horizontalAlignment = Alignment.CenterHorizontally,verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Text(stringResource(LocalizedStrings.ui_profile_photo),style = MaterialTheme.typography.titleLarge)
                if(bitmap != null) AndroidView(factory = { ZoomImageView(it,fillBounds = true).also { view -> cropView = view } },update = { view ->
                    if((view.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap !== bitmap) { view.setImageBitmap(bitmap); view.post { view.resetZoom() } }
                },modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(LocalAvatarShape.current).border(2.dp,MaterialTheme.colorScheme.primary,LocalAvatarShape.current))
                else if(error == null) CircularProgressIndicator()
                Text(error ?: "Приблизьте фото и переместите нужную область в рамку.",style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedButton(onClick = onDismiss,modifier = Modifier.weight(1f)) { Text(stringResource(LocalizedStrings.ui_cancellation)) }
                    Button(enabled = bitmap != null,onClick = { runCatching { cropView?.cropSquare() ?: kotlin.error("Нет фото") }.onSuccess(onCrop).onFailure { error = "Не удалось обрезать фото" } },modifier = Modifier.weight(1f)) { Text(stringResource(LocalizedStrings.ui_apply)) }
                }
            }
        }
    }
}
