package app.submarine.ui

import androidx.activity.compose.BackHandler

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DataObject
import androidx.compose.material.icons.outlined.Pets
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Train
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import app.submarine.R.string as Strings
import app.submarine.core.*
import kotlinx.coroutines.delay

@Composable internal fun MacroVariablePicker(
    state:VaultState?,
    enabled:Boolean=true,
    compact:Boolean=false,
    modifier:Modifier=Modifier,
    commands:List<ChatMacro> = emptyList(),
    scrolledBackdrop:ScrolledBackdrop?=LocalScrolledBackdrop.current,
    openTrains:(()->Unit)?=null,
    openWeather:(()->Unit)?=null,
    activeIndicator:Boolean=false,
    radioAction:(()->Unit)?=null,
    radioSelected:Boolean=false,
    preserveKeyboard:Boolean=false,
    pixelPet:PixelPetMacro?=null,
    blockOpen:Boolean=false,
    insert:(String)->Unit
) {
    val values=state?.localMacroValues().orEmpty()
    if(values.isEmpty() && commands.isEmpty() && openTrains==null && openWeather==null && radioAction==null && pixelPet==null) return
    var expanded by remember { mutableStateOf(false) }
    var keepAnchorFocus by remember { mutableStateOf(false) }
    val anchorView=LocalView.current
    fun openMenu() {
        if(blockOpen) return
        val imeVisible=ViewCompat.getRootWindowInsets(anchorView)?.isVisible(WindowInsetsCompat.Type.ime())==true
        keepAnchorFocus=preserveKeyboard || imeVisible
        expanded=true
    }
    BackHandler(expanded && keepAnchorFocus) { expanded=false }
    val label=stringResource(when { openTrains!=null || openWeather!=null || radioAction!=null || pixelPet!=null -> Strings.macro_title; commands.isEmpty() -> Strings.macro_insert_variable
        else -> Strings.macro_insert_command_or_variable })
    val indicatorDescription=stringResource(Strings.train_countdown_active)
    Box(modifier,contentAlignment=Alignment.Center) {
        if(compact) IconButton(enabled=enabled,onClick=::openMenu,modifier=Modifier.size(42.dp)
            .then(if(activeIndicator) Modifier.semantics { stateDescription=indicatorDescription } else Modifier)) {
            Icon(Icons.Outlined.DataObject,label,Modifier.size(19.dp))
        } else FilledTonalButton(enabled=enabled,onClick=::openMenu,colors=popupButtonColors()) {
            Icon(Icons.Outlined.DataObject,null,Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(label)
        }
        if(compact) AnimatedVisibility(activeIndicator,modifier=Modifier.align(Alignment.TopEnd).padding(top=4.dp,end=5.dp),
            enter=fadeIn(),exit=fadeOut()) {
            Box(Modifier.size(8.dp).background(Color(0xFFE43F50),CircleShape))
        }
        MacroPopupBackdrop(scrolledBackdrop) {
            FrostedDropdownMenu(expanded,{expanded=false},fadeScrollEdges=true,scrolledBackdrop=scrolledBackdrop,
                keepAnchorFocus=keepAnchorFocus,contentPadding=PaddingValues(8.dp),itemSpacing=4.dp,
                allowStandardBlur=true) {
                if(radioAction!=null) MacroMenuItem(
                    text={ Text(if(radioSelected) "Отключить радиограмму" else "Отправить радиограмму") },
                    leadingIcon={ Text("· − ·") },onClick={ expanded=false; radioAction() })
                if(openTrains!=null) MacroMenuItem(text={ Text(stringResource(Strings.train_macro_title)) },
                    leadingIcon={ Icon(Icons.Outlined.Train,null) },onClick={ expanded=false; openTrains() })
                if(openWeather!=null) MacroMenuItem(text={ Text(stringResource(Strings.weather_macro_title)) },
                    leadingIcon={ Icon(Icons.Outlined.WbSunny,null) },onClick={ expanded=false; openWeather() })
                if(pixelPet!=null) for(pet in listOf(PixelPet.CAT,PixelPet.OCTOPUS,pixelPet.dancer).filter { it.kind in pixelPet.kinds }) MacroMenuItem(
                    text={ Text(stringResource(when {
                        pet in pixelPet.active -> pet.hide
                        pet.dancer>=0 -> Strings.macro_dancer
                        else -> pet.show
                    })) },
                    leadingIcon={
                        if(pet==PixelPet.CAT) Icon(Icons.Outlined.Pets,null)
                        else if(pet==PixelPet.OCTOPUS) Canvas(Modifier.size(24.dp)) { drawOctopus(PetPose.WATCH,0f) }
                        else DancerIcon(pet,pet in pixelPet.active)
                    },
                    onClick={ expanded=false; pixelPet.toggle(pet) })
                for(command in commands) MacroMenuItem(
                    text={ Text("${command.command} · ${command.name}") },
                    onClick={ expanded=false; insert(command.command) }
                )
                for((name,value) in values.toSortedMap()) MacroMenuItem(
                    text={ Text("${macroToken(name)} · ${value.render() ?: "—"}",maxLines=2,overflow=androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                    onClick={ expanded=false; insert(macroToken(name)) }
                )
            }
        }
    }
}

@Composable private fun MacroMenuItem(
    text:@Composable ()->Unit,onClick:()->Unit,leadingIcon:(@Composable ()->Unit)?=null
) {
    val colors=MaterialTheme.colorScheme
    DropdownMenuItem(
        text=text,onClick=onClick,leadingIcon=leadingIcon,
        modifier=Modifier.clip(CircleShape).background(colors.secondaryContainer),
        colors=MenuDefaults.itemColors(textColor=colors.onSecondaryContainer,
            leadingIconColor=colors.onSecondaryContainer)
    )
}

@Composable internal fun macroClock(enabled:Boolean):Long {
    val now by produceState(System.currentTimeMillis(),enabled) {
        while(enabled) {
            value=System.currentTimeMillis()
            delay(15_000)
        }
    }
    return now
}

@Composable internal fun macroStatusLabel(status:RenderedMacroText):String = when {
    status.unavailable -> stringResource(Strings.macro_status_unavailable,status.text)
    status.stale -> stringResource(Strings.macro_status_stale,status.text)
    else -> status.text
}

@Composable internal fun MacroStatusPreview(status:RenderedMacroText) {
    var showDetails by remember { mutableStateOf(false) }
    val label=macroStatusLabel(status)
    if(label.isNotBlank()) Row(verticalAlignment=Alignment.CenterVertically) {
        Text(label,Modifier.weight(1f,fill=false))
        if(status.names.isNotEmpty()) IconButton(onClick={showDetails=true},modifier=Modifier.size(40.dp)) {
            Icon(Icons.Outlined.Refresh,stringResource(Strings.macro_update_details),Modifier.size(18.dp))
        }
    }
    if(showDetails) {
        val time=if(status.latestUpdate==0L) stringResource(Strings.macro_no_successful_update) else {
            val formatted=java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,java.text.DateFormat.SHORT)
                .format(java.util.Date(status.latestUpdate))
            stringResource(Strings.macro_latest_update,formatted)
        }
        FrostedAlertDialog(
            onDismissRequest={showDetails=false},
            title={Text(stringResource(Strings.macro_update_details))},
            text={Text(time)},
            confirmButton={FilledTonalButton(onClick={showDetails=false}) { Text(stringResource(Strings.ui_close)) }}
        )
    }
}

internal fun String.appendMacroToken(token:String,limit:Int):String {
    val suffix=if(isEmpty() || last().isWhitespace()) token else " $token"
    return if(length+suffix.length<=limit) this+suffix else this
}
