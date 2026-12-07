package app.submarine.widget

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import app.submarine.ui.FrostedAlertDialog
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.submarine.R
import app.submarine.ui.SubmarineTheme
import kotlin.math.roundToInt

private val styles=listOf("Компактные кнопки","Карточка без кнопок","Крупное обновление","Только круг")
private val taps=linkedMapOf("refresh" to "Обновить статус","open" to "Открыть приложение","settings" to "Настройки виджета")

@Composable internal fun WidgetSettingsEntry() {
    val context=LocalContext.current
    var choices by remember { mutableStateOf<IntArray?>(null) }
    fun open(id:Int) {
        choices=null
        context.startActivity(Intent(context,WidgetSettings::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id))
    }
    FilledTonalButton(onClick={
        val ids=WidgetState.ids(context)
        if(ids.size==1) open(ids.first()) else choices=ids
    }) { Text(stringResource(LocalizedStrings.ui_desktop_widgets)) }
    choices?.let { ids ->
        FrostedAlertDialog(onDismissRequest={choices=null},title={Text(stringResource(LocalizedStrings.ui_desktop_widgets))},text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if(ids.isEmpty()) Text(stringResource(LocalizedStrings.ui_add_submarine_communication_from_the_list_of))
                ids.forEachIndexed { index,id ->
                    TextButton(onClick={open(id)}) { Text("${index+1} · ${styles[WidgetState.layout(context,id)]}") }
                }
            }
        },confirmButton={FilledTonalButton(onClick={choices=null}) { Text(stringResource(LocalizedStrings.ui_close)) }})
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun Options(title:String,labels:List<String>,selected:Int,choose:(Int)->Unit) {
    Text(title,style=MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i,label -> FilterChip(selected=i==selected,onClick={choose(i)},label={Text(label)}) }
    }
}

@Composable private fun Preview(id:Int,style:Int,rounded:Boolean,motion:Int,lightCard:Boolean,transparency:Int,checked:Long) {
    val context=LocalContext.current
    val views=remember(id,style,rounded,motion,checked,lightCard) {
        WidgetState.layoutViews(context,id,style,rounded,motion,WidgetState.access(context),lightCard=lightCard)
    }
    Box(Modifier.fillMaxWidth().height(100.dp).clip(RoundedCornerShape(22.dp))
        .background(Brush.linearGradient(listOf(Color(0xff517580),Color(0xff163846)))),contentAlignment=Alignment.Center) {
        key(views) {
            AndroidView(factory={ c ->
                FrameLayout(c).apply {
                    val child=views.apply(c,this)
                    fun disableClicks(v:View) {
                        v.isClickable=false; v.isFocusable=false
                        if(v is android.view.ViewGroup) for(i in 0 until v.childCount) disableClicks(v.getChildAt(i))
                    }
                    disableClicks(child)
                    importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                    addView(child)
                }
            },update={ host -> host.findViewById<ImageView>(R.id.widget_back)?.imageAlpha=255*(100-transparency)/100 },
                modifier=Modifier.padding(horizontal=16.dp).widthIn(max=330.dp).fillMaxWidth().height(74.dp))
        }
    }
}

class WidgetSettings:ComponentActivity() {
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        val p=WidgetState.prefs(this)
        val id=intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,-1)
        if(id !in WidgetState.ids(this)) { finish(); return }
        setContent { SubmarineTheme {
            var tab by rememberSaveable { mutableIntStateOf(0) }
            var minutes by rememberSaveable { mutableIntStateOf(p.getInt("minutes",60)) }
            var style by rememberSaveable { mutableIntStateOf(WidgetState.layout(this,id)) }
            var lightCard by rememberSaveable { mutableStateOf(p.getBoolean("lightCard-$id",false)) }
            var rounded by rememberSaveable { mutableStateOf(p.getBoolean("rounded-$id",true)) }
            var motion by rememberSaveable { mutableIntStateOf(p.getInt("motion",1)) }
            var transparency by rememberSaveable { mutableFloatStateOf(p.getInt("transparency",10).toFloat()) }
            var tap by rememberSaveable { mutableStateOf(p.getString("tap-$id",if(style==3) "settings" else "open")!!) }
            var checked by remember { mutableLongStateOf(p.getLong("checked",0)) }
            DisposableEffect(p) {
                val listener=SharedPreferences.OnSharedPreferenceChangeListener { prefs,k -> if(k=="checked") checked=prefs.getLong(k,0) }
                p.registerOnSharedPreferenceChangeListener(listener)
                onDispose { p.unregisterOnSharedPreferenceChangeListener(listener) }
            }
            Surface(Modifier.fillMaxSize()) { Column(Modifier.systemBarsPadding()) {
                Text(stringResource(LocalizedStrings.ui_communication_widget),Modifier.padding(start=20.dp,top=12.dp,bottom=8.dp),style=MaterialTheme.typography.headlineSmall)
                TabRow(selectedTabIndex=tab) {
                    listOf("Этот виджет","Все виджеты").forEachIndexed { i,label -> Tab(selected=tab==i,onClick={tab=i},text={Text(label)}) }
                }
                Crossfade(tab,Modifier.weight(1f),label="Widget settings page") { page ->
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Preview(id,style,rounded,motion,lightCard,transparency.roundToInt(),checked)
                        Surface(shape=RoundedCornerShape(20.dp),color=MaterialTheme.colorScheme.surfaceContainer) {
                            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                                if(page==0) {
                                    Options("Вид на рабочем столе",styles,style) { style=it }
                                    if(style==3) Text(stringResource(LocalizedStrings.ui_submarine_and_status_point_on_a_transparent),style=MaterialTheme.typography.bodySmall)
                                    if(style!=3) Options("Фон карточки",listOf("Тёмный","Светлый"),if(lightCard) 1 else 0) { lightCard=it==1 }
                                    Options("Подлодка",listOf(stringResource(R.string.ui_submarine_rounded),stringResource(R.string.ui_submarine_pixel)),if(rounded) 0 else 1) { rounded=it==0 }
                                    HorizontalDivider()
                                    Options("При нажатии на виджет",taps.values.toList(),taps.keys.indexOf(tap)) { tap=taps.keys.elementAt(it) }
                                } else {
                                    val intervals=listOf(0,30,60,180)
                                    Options("Проверять доступность",listOf("Вручную","30 минут","1 час","3 часа"),intervals.indexOf(minutes)) { minutes=intervals[it] }
                                    FilledTonalButton(onClick={WidgetState.refresh(this@WidgetSettings)}) { Text(stringResource(LocalizedStrings.ui_update_status)) }
                                    HorizontalDivider()
                                    Options("Движение подлодки",listOf("Без анимации","При смене статуса","Постоянно"),motion) { motion=it }
                                    Text(stringResource(LocalizedStrings.ui_background_transparency_1_s, transparency.roundToInt()),style=MaterialTheme.typography.titleSmall)
                                    Slider(value=transparency,onValueChange={transparency=it},valueRange=0f..100f)
                                    Text(stringResource(LocalizedStrings.ui_only_the_cards_have_a_background),style=MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
                Surface(shadowElevation=4.dp) {
                    Button(onClick={
                        p.edit().putInt("minutes",minutes).putInt("layout-$id",style).putBoolean("rounded-$id",rounded)
                            .putBoolean("lightCard-$id",lightCard).putString("tap-$id",tap).putInt("motion",motion).putInt("transparency",transparency.roundToInt()).apply()
                        WidgetState.schedule(this@WidgetSettings); WidgetState.draw(this@WidgetSettings); finish()
                    },modifier=Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=8.dp)) { Text(stringResource(LocalizedStrings.ui_save)) }
                }
            } }
        } }
    }
}
