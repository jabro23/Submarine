package app.submarine.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.ImageDecoder
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import app.submarine.R
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun rememberAttachmentCamera(onSelect:(List<Uri>)->Unit):()->Unit {
    val context=LocalContext.current
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var preview by rememberSaveable { mutableStateOf<String?>(null) }
    fun uri(path:String)=FileProvider.getUriForFile(context,context.packageName+".files",File(path))
    fun clearPreview() {
        preview?.let { File(it).delete() }
        preview=null
    }
    fun failure() { Toast.makeText(context,"Не удалось открыть камеру или сохранить снимок",Toast.LENGTH_SHORT).show() }
    val take=rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val path=pending
        pending=null
        if(path!=null) {
            if(success && File(path).length()>0) {
                clearPreview()
                preview=path
            } else File(path).delete()
        }
    }
    fun capture() {
        if(pending!=null) return
        try {
            val directory=File(context.cacheDir,"exports/camera").apply { mkdirs() }
            val cutoff=System.currentTimeMillis()-24*60*60*1000L
            directory.listFiles()?.filter { it.lastModified()<cutoff && it.path!=preview }?.forEach { it.delete() }
            val file=File.createTempFile("photo-",".jpg",directory)
            pending=file.path
            take.launch(uri(file.path))
        } catch(_:Exception) {
            pending?.let { File(it).delete() }
            pending=null
            failure()
        }
    }
    val permission=rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        if(allowed) capture()
        else Toast.makeText(context,"Разрешите доступ к камере для съёмки",Toast.LENGTH_SHORT).show()
    }
    fun open() {
        if(ContextCompat.checkSelfPermission(context,Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED) capture()
        else permission.launch(Manifest.permission.CAMERA)
    }
    preview?.let { path ->
        var loaded by remember(path) { mutableStateOf(false) }
        val bitmap by produceState<android.graphics.Bitmap?>(null,path) {
            value=withContext(Dispatchers.IO) {
                runCatching {
                    if(android.os.Build.VERSION.SDK_INT < 28) app.submarine.data.legacyBitmap(File(path), 1200) else ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(path))) { decoder,info,_ ->
                        val sample=(maxOf(info.size.width,info.size.height)/1200).coerceAtLeast(1)
                        decoder.setTargetSampleSize(sample)
                    }
                }.getOrNull()
            }
            loaded=true
        }
        FrostedAlertDialog(
            onDismissRequest=::clearPreview,
            shape=RoundedCornerShape(28.dp),
            title={
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Text("Снимок",Modifier.weight(1f))
                    val colors=MaterialTheme.colorScheme
                    FilledTonalIconButton(
                        onClick=::clearPreview,
                        shape=CircleShape,
                        colors=IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor=popupControlFill(AlertDialogDefaults.containerColor,colors.onSurface),
                            contentColor=colors.onSurface
                        )
                    ) {
                        Icon(Icons.Outlined.Close,stringResource(R.string.ui_cancellation),Modifier.size(20.dp))
                    }
                }
            },
            text={
                Box(Modifier.fillMaxWidth().heightIn(min=100.dp,max=320.dp),contentAlignment=Alignment.Center) {
                    val photo=bitmap
                    if(photo!=null) Image(photo.asImageBitmap(),"Предпросмотр снимка",Modifier.fillMaxWidth(),contentScale=ContentScale.Fit)
                    else if(!loaded) CircularProgressIndicator()
                    else Text("Не удалось открыть снимок")
                }
            },
            confirmButton={
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    val button=Modifier.weight(1f).fillMaxHeight().heightIn(min=48.dp)
                    val padding=PaddingValues(horizontal=10.dp,vertical=10.dp)
                    FilledTonalButton(onClick=::open,enabled=pending==null,modifier=button,contentPadding=padding) {
                        Text(stringResource(R.string.attachment_retake_photo),textAlign=TextAlign.Center)
                    }
                    Button(enabled=bitmap!=null && pending==null,modifier=button,contentPadding=padding,onClick={
                        preview=null
                        onSelect(listOf(uri(path)))
                    }) { Text(stringResource(android.R.string.ok),textAlign=TextAlign.Center) }
                }
            }
        )
    }
    return ::open
}
