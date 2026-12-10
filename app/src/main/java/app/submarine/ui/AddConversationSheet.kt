package app.submarine.ui

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp

@Composable internal fun GroupIcon(size:Int=44) {
    Surface(shape=LocalAvatarShape.current,color=MaterialTheme.colorScheme.primaryContainer) {
        Box(Modifier.size(size.dp),contentAlignment=Alignment.Center) {
            Icon(Icons.Outlined.Groups,null,Modifier.size((size*0.55f).dp),tint=MaterialTheme.colorScheme.onPrimaryContainer)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun AddConversationSheet(close:()->Unit,contact:()->Unit,group:()->Unit,backdrop:ScrolledBackdrop?) {
    val shape=BottomSheetDefaults.ExpandedShape
    val colors=MaterialTheme.colorScheme
    val color=BottomSheetDefaults.ContainerColor
    ModalBottomSheet(
        onDismissRequest=close,sheetState=rememberModalBottomSheetState(skipPartiallyExpanded=true),
        shape=shape,containerColor=Color.Transparent,dragHandle=null,
        contentWindowInsets={ WindowInsets(0,0,0,0) }
    ) {
        Surface(
            modifier=Modifier.fillMaxWidth().cardBackdrop(shape,scroll=backdrop,minimumBlur=if(backdrop!=null) 13.dp else 0.dp),
            shape=shape,color=if(backdrop!=null) color.copy(alpha=.88f) else frostedTint(color,.74f),
            contentColor=colors.onSurface
        ) {
            Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(start=20.dp,end=20.dp,bottom=24.dp),
                verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Box(Modifier.fillMaxWidth(),contentAlignment=Alignment.Center) { BottomSheetDefaults.DragHandle() }
                Text(stringResource(LocalizedStrings.ui_start_communicating),style=MaterialTheme.typography.headlineSmall,modifier=Modifier.padding(bottom=6.dp))
                MenuOption(Icons.Outlined.PersonAdd,"Добавить контакт","QR-код или ссылка-приглашение",contact)
                MenuOption(Icons.Outlined.Groups,"Создать группу","Пригласить людей из контактов",group)
            }
        }
    }
}

@Composable internal fun MenuOption(icon:ImageVector,title:String,detail:String,click:()->Unit,enabled:Boolean=true) {
    Surface(onClick=click,enabled=enabled,modifier=Modifier.cardBackdrop(20.dp),shape=RoundedCornerShape(20.dp),color=frostedTint(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        Row(Modifier.fillMaxWidth().padding(16.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            Surface(shape=RoundedCornerShape(14.dp),color=MaterialTheme.colorScheme.primaryContainer) { Icon(icon,null,Modifier.padding(11.dp),tint=MaterialTheme.colorScheme.onPrimaryContainer) }
            Column(Modifier.weight(1f)) {
                Text(title,style=MaterialTheme.typography.titleMedium,color=androidx.compose.ui.graphics.lerp(
                    MaterialTheme.colorScheme.onSurface,MaterialTheme.colorScheme.primary,.48f*LocalConversationAccentStrength.current))
                Text(detail,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(Icons.Outlined.ChevronRight,null)
        }
    }
}

@Composable internal fun GroupInvitationCard(title:String,canOpen:Boolean,waiting:Boolean,open:()->Unit) {
    val colors=MaterialTheme.colorScheme
    Surface(modifier=Modifier.widthIn(max=258.dp).fillMaxWidth(),shape=RoundedCornerShape(20.dp),
        color=colors.surface,border=androidx.compose.foundation.BorderStroke(1.dp,colors.outlineVariant)) {
        Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                GroupIcon(42)
                Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(2.dp)) {
                    Text(stringResource(LocalizedStrings.ui_group_invitation),style=MaterialTheme.typography.labelMedium,color=colors.onSurfaceVariant)
                    Text(title,style=MaterialTheme.typography.titleMedium,color=colors.onSurface)
                }
            }
            if(canOpen || waiting) Button(onClick=open,enabled=canOpen,modifier=Modifier.fillMaxWidth().heightIn(min=44.dp),shape=RoundedCornerShape(14.dp),
                contentPadding=PaddingValues(horizontal=14.dp,vertical=8.dp),
                colors=ButtonDefaults.buttonColors(containerColor=colors.primary,contentColor=colors.onPrimary)) {
                Text(stringResource(if(waiting) LocalizedStrings.group_invitation_waiting else LocalizedStrings.ui_open_a_team),Modifier.weight(1f))
                Icon(Icons.Outlined.ChevronRight,null,Modifier.size(20.dp))
            }
        }
    }
}
