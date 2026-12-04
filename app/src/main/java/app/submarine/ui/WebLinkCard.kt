package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import android.graphics.Bitmap
import android.util.Base64
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.submarine.core.Attachment
import app.submarine.data.Repository
import app.submarine.net.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL

@Composable internal fun ColumnScope.MessageTextWithLinkPreview(text:String) {
    val link=remember(text) { if(text.startsWith("Файл без шифрования · ")) null else firstWebLink(text) }
    if(text.startsWith("Файл без шифрования · ") && validPublicFileUrl(text.substringAfterLast('\n'))) {
        val url=text.substringAfterLast('\n')
        val opener=LocalUriHandler.current
        Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text(stringResource(LocalizedStrings.ui_yandex_disk),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
            Text(text.substringAfter(" · ").substringBeforeLast('\n'),style=MaterialTheme.typography.titleSmall)
            Surface(shape=RoundedCornerShape(12.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
                Column(Modifier.padding(horizontal=12.dp,vertical=8.dp)) {
                    Text(stringResource(LocalizedStrings.ui_access_by_link),style=MaterialTheme.typography.labelLarge)
                    Text(stringResource(LocalizedStrings.ui_file_without_encryption),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Button(onClick={opener.openUri(url)},shape=RoundedCornerShape(14.dp)) { Text(stringResource(LocalizedStrings.ui_open_file)) }
        }
        return
    }
    val style=MaterialTheme.typography.bodyMedium
    if(link==null) { EmojiText(text,style=style); return }
    val before=text.substringBefore(link).trimEnd()
    val after=text.substringAfter(link).trimStart()
    Column {
        if(before.isNotEmpty()) EmojiText(before,style=style)
        Text(link,style=style,maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
        if(after.isNotEmpty()) EmojiText(after,style=style)
    }
}

@Composable internal fun CopyMessageLinkCommand(text:String,onCopied:(showNotice:Boolean)->Unit) {
    val link=remember(text) { firstWebLink(text) } ?: return
    val context=androidx.compose.ui.platform.LocalContext.current
    QuickCommand(stringResource(LocalizedStrings.ui_copy_the_link),Icons.Outlined.ContentCopy) {
        context.getSystemService(android.content.ClipboardManager::class.java)
            .setPrimaryClip(android.content.ClipData.newPlainText("Ссылка",link))
        onCopied(android.os.Build.VERSION.SDK_INT<33)
    }
}

private data class LinkTile(val title:String,val bitmap:Bitmap?)
private val tiles=android.util.LruCache<String,LinkTile>(24)

@OptIn(ExperimentalFoundationApi::class)
@Composable internal fun WebLinkCard(text:String,file:Attachment?,repo:Repository,author:String,selecting:Boolean,select:()->Unit) {
    val url=remember(text) { if(text.startsWith("Файл без шифрования · ")) null else firstWebLink(text) } ?: return
    val host=remember(url) { URL(url).host }
    val uri=LocalUriHandler.current
    val preview=file?.takeIf {it.mime==LINK_PREVIEW_MIME && it.size<=128*1024}
    val cacheKey=preview?.let { it.sha256+"|"+url }
    val tile by produceState(cacheKey?.let(tiles::get),url,cacheKey) {
        value=cacheKey?.let(tiles::get)
        if(value==null && preview!=null && cacheKey!=null) {
            try { value=withContext(Dispatchers.IO) {
                val json=JSONObject(repo.attachmentBytes(author,preview).toString(Charsets.UTF_8))
                if(json.optString("url")!=url) return@withContext null
                val bitmap=json.optString("thumbnail").takeIf {it.length in 1..90_000}?.let {smallLinkBitmap(Base64.decode(it,Base64.DEFAULT))}
                LinkTile(json.optString("title").take(180).ifBlank {host},bitmap).also {tiles.put(cacheKey,it)}
            } } catch(e:CancellationException){throw e} catch(_:Exception){value=null}
        }
    }
    Row(Modifier.widthIn(max=258.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)
        .combinedClickable(onLongClick=select,onClick={if(selecting) select() else runCatching {uri.openUri(url)} })
        .animateContentSize().padding(10.dp),horizontalArrangement=Arrangement.spacedBy(10.dp),verticalAlignment=Alignment.CenterVertically) {
        tile?.bitmap?.let { Image(it.asImageBitmap(),null,Modifier.size(54.dp).clip(RoundedCornerShape(10.dp)),contentScale=ContentScale.Crop) }
        Column(Modifier.weight(1f,fill=false)) {
            Text(host,style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.primary,maxLines=1,overflow=TextOverflow.Ellipsis)
            Text(tile?.title ?: "Открыть ссылку",style=MaterialTheme.typography.titleSmall,maxLines=3,overflow=TextOverflow.Ellipsis)
        }
    }
}
