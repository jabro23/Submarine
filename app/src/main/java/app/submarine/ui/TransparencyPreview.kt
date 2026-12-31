package app.submarine.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.submarine.core.*
import app.submarine.data.Repository

@Composable internal fun TransparencyPreview(repo:Repository,state:VaultState,radius:Float,panel:Float) {
    val key=state.conversationWallpaper
    val wallpaper=rememberLoadedWallpaper(repo,key)
    val backdrop=remember { WallpaperBackdrop() }
    val blur=if(key.isEmpty()) 0f else state.copy(interfaceBlur=radius).activeInterfaceBlur()
    val shape=RoundedCornerShape(20.dp)
    val dark=resolvedDark(state)
    ConversationWallpaperTheme(wallpaper,state.conversationWallpaperAccent,dark) {
        val colors=MaterialTheme.colorScheme
        CompositionLocalProvider(LocalCardBackdrop provides backdrop,LocalBlurRadius provides blur,
            LocalScrolledBackdrop provides null,LocalBlurMessageBubbles provides state.blurMessageBubbles) {
            Box(Modifier.fillMaxWidth().clip(shape).background(colors.background)) {
                Box(Modifier.matchParentSize()) {
                    SceneWallpaper(wallpaper,state.conversationWallpaperBrightness("chat",key.isOceanWallpaper),
                        backdrop,blur,oceanBase=key.isOceanWallpaper)
                }
                Column(Modifier.fillMaxWidth().padding(8.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
                    val opacity=if(key.isEmpty()) 1f else panel
                    Row(Modifier.fillMaxWidth().floatingConversationPanel(shape,null,opacity).padding(7.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                        PreviewIcon(Icons.AutoMirrored.Filled.ArrowBack)
                        Box(Modifier.size(28.dp).background(colors.primary,CircleShape),contentAlignment=Alignment.Center) {
                            Text("М",color=colors.onPrimary,style=MaterialTheme.typography.labelMedium)
                        }
                        Text("Маша",Modifier.weight(1f),maxLines=1,overflow=TextOverflow.Ellipsis)
                        PreviewIcon(Icons.Filled.Call)
                        PreviewIcon(Icons.Filled.Videocam)
                    }
                    for(mine in listOf(false,true)) {
                        val base=if(mine) colors.secondaryContainer else colors.surfaceContainer
                        val tint=if(mine) state.outgoingBubbleTint else state.incomingBubbleTint
                        Surface(Modifier.align(if(mine) Alignment.End else Alignment.Start).messageBackdrop(shape),
                            shape=shape,color=messageTint(messageBubbleColor(base,tint))) {
                            Text(if(mine) "Уже иду!" else "Ты рядом?",Modifier.padding(horizontal=13.dp,vertical=6.dp),
                                maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.bodyMedium)
                        }
                    }
                    Row(Modifier.fillMaxWidth().floatingConversationPanel(shape,null,opacity).padding(7.dp),
                        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        PreviewIcon(Icons.Filled.EmojiEmotions)
                        Text("Сообщение",Modifier.weight(1f),maxLines=1,overflow=TextOverflow.Ellipsis,
                            style=MaterialTheme.typography.bodyMedium)
                        PreviewIcon(Icons.Filled.AttachFile)
                    }
                }
            }
        }
    }
}

@Composable private fun PreviewIcon(icon:ImageVector) {
    Box(Modifier.size(29.dp),
        contentAlignment=Alignment.Center) {
        Icon(icon,null,Modifier.size(18.dp))
    }
}
