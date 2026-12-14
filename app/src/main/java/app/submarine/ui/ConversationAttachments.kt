package app.submarine.ui

import android.graphics.drawable.BitmapDrawable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Videocam
import androidx.compose.material3.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.constrainHeight
import app.submarine.R
import app.submarine.core.GlassStyle
import app.submarine.core.Message
import app.submarine.data.Repository
import kotlinx.coroutines.CancellationException

private enum class AttachmentTab(val label: Int) {
    Photos(R.string.attachments_photos), Videos(R.string.attachments_videos),
    Audio(R.string.attachments_audio), Documents(R.string.attachments_documents)
}

@Composable internal fun ConversationAttachments(
    repo: Repository,
    messages: List<Message>?,
    scrolledBackdrop: ScrolledBackdrop?,
    close: () -> Unit,
    open: (Message) -> Unit,
    openPhoto: (Message,List<Message>) -> Unit,
    viewerOpen: Boolean = false,
    jump: (Message) -> Unit
) {
    val categories = remember(messages) {
        messages?.asReversed()?.filter { !it.deleted && it.base.attachment != null }?.groupBy { message ->
            when (message.base.attachment!!.mime.substringBefore('/')) {
                "image" -> AttachmentTab.Photos
                "video" -> AttachmentTab.Videos
                "audio" -> AttachmentTab.Audio
                else -> AttachmentTab.Documents
            }
        }
    }
    var tab by remember { mutableStateOf(AttachmentTab.Photos) }
    var displayedTab by remember { mutableStateOf(tab) }
    val listOpacity=remember { Animatable(1f) }
    LaunchedEffect(tab) {
        if(displayedTab!=tab) {
            listOpacity.animateTo(0f,tween(75))
            displayedTab=tab
        }
        listOpacity.animateTo(1f,tween(175))
    }
    MediaDialogWithAction(close,allowDismiss=!viewerOpen,blurBehind=false,fixedWindowSize=true) { interactive, dismiss ->
        val shape = RoundedCornerShape(28.dp)
        val colors=MaterialTheme.colorScheme
        val rowTextStyle=MaterialTheme.typography.bodyLarge
        val rowHeight=maxOf(62.dp,with(LocalDensity.current) { rowTextStyle.lineHeight.toDp()*2+20.dp })
        val rows=categories?.get(displayedTab).orEmpty()
        val visibleRows=rows.size.coerceAtMost(6)
        val targetHeight=(rowHeight*visibleRows+6.dp*(visibleRows-1).coerceAtLeast(0)).coerceIn(124.dp,330.dp)
        val animatedHeight=animateDpAsState(targetHeight,tween(260),label="Attachment viewport height")
        val latestTarget by rememberUpdatedState(targetHeight)
        val resizing by remember { derivedStateOf { animatedHeight.value!=latestTarget } }
        val glass=useLightControlTransparency()
        val glassReveal=remember { Animatable(1f) }
        LaunchedEffect(resizing,glass) {
            if(resizing || !glass) glassReveal.snapTo(0f)
            else glassReveal.animateTo(1f,tween(220))
        }
        Surface(Modifier.padding(20.dp).widthIn(max = 480.dp).fillMaxWidth(),
            shape=shape,color=Color.Transparent,contentColor=colors.onSurface) {
            Box {
                // Only plain blur tracks the changing size. Fade the lens in on a separate background layer.
                CompositionLocalProvider(LocalGlassStyle provides GlassStyle.CLASSIC) {
                    Box(Modifier.matchParentSize().popupBackdrop(shape,scrolledBackdrop,10.dp)
                        .background(frostedTint(colors.surfaceContainerHigh,.88f)))
                }
                if(glass && !resizing) {
                    Box(Modifier.matchParentSize().graphicsLayer { alpha=glassReveal.value }
                        .popupBackdrop(shape,scrolledBackdrop,10.dp)
                        .background(frostedTint(colors.surfaceContainerHigh,.88f)))
                }
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.conversation_attachments), style = MaterialTheme.typography.titleLarge)
                    val categoryScroll=rememberScrollState()
                    Row(Modifier.fillMaxWidth().horizontalEdgeFade(categoryScroll).horizontalScroll(categoryScroll),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        AttachmentTab.entries.forEach { category ->
                            val count = categories?.get(category)?.size ?: 0
                            val selected=tab==category
                            val fill by animateColorAsState(if(selected) colors.primary else colors.surfaceContainerLow,
                                tween(180),label="Attachment tab background")
                            val ink by animateColorAsState(if(selected) colors.onPrimary else colors.onSurface,
                                tween(180),label="Attachment tab label")
                            FilterChip(selected=selected,enabled=interactive,onClick={ tab=category },shape=RoundedCornerShape(16.dp),
                                border=FilterChipDefaults.filterChipBorder(enabled=interactive,selected=selected,
                                    borderColor=colors.outlineVariant,selectedBorderColor=colors.primary),
                                colors=FilterChipDefaults.filterChipColors(containerColor=fill,selectedContainerColor=fill,
                                    labelColor=ink,selectedLabelColor=ink),
                                label = { Text(stringResource(R.string.attachments_category_count, stringResource(category.label), count)) })
                        }
                    }
                    Box(Modifier.weight(1f,fill=false).fillMaxWidth().clipToBounds().layout { measurable,constraints ->
                        // Measure the list at its final height. Only its visible viewport changes during the transition.
                        val contentHeight=constraints.constrainHeight(targetHeight.roundToPx())
                        val content=measurable.measure(constraints.copy(minHeight=contentHeight,maxHeight=contentHeight))
                        val height=constraints.constrainHeight(animatedHeight.value.roundToPx())
                        layout(content.width,height) { content.placeRelative(0,0) }
                    }) {
                        key(displayedTab) {
                            val category=displayedTab
                            val list = rememberLazyListState()
                            Box(Modifier.fillMaxSize().graphicsLayer { alpha=listOpacity.value }, contentAlignment = Alignment.Center) {
                                if (categories == null) CircularProgressIndicator(Modifier.size(24.dp))
                                else if (rows.isEmpty()) Text(stringResource(R.string.attachments_empty),
                                    modifier=Modifier.fillMaxWidth().padding(horizontal=12.dp),textAlign=TextAlign.Center,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                                else LazyColumn(Modifier.fillMaxWidth().verticalEdgeFade(list), state = list,
                                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(rows, key = { it.base.id }) { message ->
                                        Surface(shape = RoundedCornerShape(16.dp),
                                            color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = .8f)) {
                                            Row(Modifier.fillMaxWidth().height(rowHeight).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                                                Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                                                    .clickable(enabled=interactive && category==tab && !viewerOpen) {
                                                        if(category==AttachmentTab.Photos) openPhoto(message,rows)
                                                        else dismiss { open(message) }
                                                    }.padding(6.dp),
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                    AttachmentLibraryIcon(repo, message, category)
                                                    Text(message.base.attachment!!.name,style=rowTextStyle,maxLines=2,overflow=TextOverflow.Ellipsis)
                                                }
                                                FilledTonalIconButton(enabled=interactive && category==tab,onClick={ dismiss { jump(message) } }) {
                                                    Icon(Icons.AutoMirrored.Outlined.ArrowForward, stringResource(R.string.attachments_jump))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Button(onClick = { dismiss(null) }, enabled = interactive,
                        colors=ButtonDefaults.buttonColors(containerColor=colors.secondary,contentColor=colors.onSecondary),
                        modifier = Modifier.align(Alignment.End)) { Text(stringResource(R.string.ui_close)) }
                }
            }
        }
    }
}

@Composable private fun AttachmentLibraryIcon(repo: Repository, message: Message, tab: AttachmentTab) {
    val file = checkNotNull(message.base.attachment)
    val owner = message.base.origin
    val image by produceState<BitmapDrawable?>(null, repo, owner, file) {
        // A preview never starts a download. Opening the row uses the normal attachment viewer.
        if (tab == AttachmentTab.Photos) {
            value = try {
                repo.attachmentCache.load(owner, file, large = false, still = true) { repo.attachmentBytes(owner, file) } as? BitmapDrawable
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }
    val thumbnail = image
    if (thumbnail != null) Image(thumbnail.bitmap.asImageBitmap(), null,
        Modifier.size(42.dp).clip(RoundedCornerShape(8.dp)), contentScale = ContentScale.Crop)
    else Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) {
        val icon = when (tab) {
            AttachmentTab.Photos -> Icons.Outlined.Image
            AttachmentTab.Videos -> Icons.Outlined.Videocam
            AttachmentTab.Audio -> Icons.Outlined.AudioFile
            AttachmentTab.Documents -> Icons.Outlined.AttachFile
        }
        Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
    }
}
