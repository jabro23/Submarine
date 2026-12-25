package app.submarine.widget

import androidx.compose.ui.res.stringResource
import app.submarine.R.string as LocalizedStrings
import app.submarine.ui.FrostedDropdownMenu
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import android.view.View
import android.view.Window
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.submarine.R
import app.submarine.SubmarineApp
import app.submarine.core.VaultState
import app.submarine.ui.SubmarineTheme
import app.submarine.ui.resolvedDark
import kotlin.math.roundToInt

private val styles=listOf("Компактные кнопки","Карточка без кнопок","Крупное обновление","Только круг")
private val taps=linkedMapOf("refresh" to "Обновить статус","open" to "Открыть приложение","settings" to "Настройки виджета")
internal const val EXTRA_WIDGET_ONLY="app.submarine.widget.WIDGET_ONLY"

@Composable internal fun WidgetSettingsTheme(state:VaultState,window:Window,content:@Composable ()->Unit) {
    val dark=resolvedDark(state)
    SideEffect {
        if(android.os.Build.VERSION.SDK_INT >= 29) window.isNavigationBarContrastEnforced=false
        if(android.os.Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced=false
        WindowCompat.getInsetsController(window,window.decorView).apply {
            isAppearanceLightStatusBars=!dark
            isAppearanceLightNavigationBars=!dark
        }
    }
    SubmarineTheme(dark,state.themePalette,state.fontScale,state.fontStyle,state.boldText,content)
}

@Composable internal fun WidgetSettingsEntry() {
    val context=LocalContext.current
    FilledTonalButton(onClick={ context.startActivity(Intent(context,DesktopWidgets::class.java)) }) {
        Text(stringResource(LocalizedStrings.ui_desktop_widgets))
    }
}

class DesktopWidgets:ComponentActivity() {
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app=application as SubmarineApp
        val manager=AppWidgetManager.getInstance(this)
        val network=ComponentName(this,ConnectionWidget::class.java)
        setContent {
            val state by app.repository.state.collectAsStateWithLifecycle()
            val ready by app.repository.ready.collectAsStateWithLifecycle()
            WidgetSettingsTheme(state,window) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(LocalizedStrings.ui_desktop_widgets),style=MaterialTheme.typography.headlineSmall)
                        DesktopWidgetCard(manager,network,stringResource(R.string.widget_catalog_connection),true,WidgetSettings::class.java)
                        for(kind in MacroWidgetKind.entries) {
                            val label=if(kind==MacroWidgetKind.WEATHER) R.string.widget_catalog_weather else R.string.widget_catalog_trains
                            DesktopWidgetCard(manager,MacroWidgetState.component(this@DesktopWidgets,kind),stringResource(label),
                                ready && kind.enabled(state),MacroWidgetSettings::class.java,showDisabledHint=ready)
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun DesktopWidgetCard(manager:AppWidgetManager,provider:ComponentName,title:String,canAdd:Boolean,
    settings:Class<out ComponentActivity>,showDisabledHint:Boolean=true) {
    val context=LocalContext.current
    val sharedSettings=settings==WidgetSettings::class.java
    var ids by remember(provider) { mutableStateOf(manager.getAppWidgetIds(provider)) }
    var choose by rememberSaveable { mutableStateOf(false) }
    LifecycleResumeEffect(provider) {
        ids=manager.getAppWidgetIds(provider)
        onPauseOrDispose { choose=false }
    }
    fun open(id:Int?=null) {
        val intent=Intent(context,settings)
        if(id!=null) intent.putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id)
        context.startActivity(intent)
    }
    Card(shape=RoundedCornerShape(22.dp),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text(title,style=MaterialTheme.typography.titleMedium)
            if(!canAdd && showDisabledHint) Text(stringResource(R.string.widget_catalog_enable_macro),style=MaterialTheme.typography.bodyMedium)
            if(canAdd && !manager.isRequestPinAppWidgetSupported && ids.isEmpty())
                Text(stringResource(R.string.widget_catalog_add_from_home),style=MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                if(canAdd && manager.isRequestPinAppWidgetSupported)
                    FilledTonalButton(onClick={ manager.requestPinAppWidget(provider,null,null) }) {
                        Text(stringResource(R.string.share_add_widget))
                    }
                if(ids.isNotEmpty() || sharedSettings) Box {
                    FilledTonalButton(onClick={
                        ids=manager.getAppWidgetIds(provider)
                        if(ids.size>1) choose=true
                        else if(ids.isNotEmpty() || sharedSettings) open(ids.singleOrNull())
                    }) { Text(stringResource(R.string.widget_catalog_configure)) }
                    FrostedDropdownMenu(choose,{choose=false}) {
                        for((index,id) in ids.withIndex()) {
                            DropdownMenuItem(text={ Text(stringResource(R.string.widget_catalog_instance,title,index+1)) },
                                onClick={choose=false; open(id)})
                        }
                        if(sharedSettings) DropdownMenuItem(text={ Text(stringResource(R.string.widget_all_widgets)) },
                            onClick={choose=false; open()})
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun Options(title:String,labels:List<String>,selected:Int,choose:(Int)->Unit) {
    Text(title,style=MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        labels.forEachIndexed { i,label -> FilterChip(selected=i==selected,onClick={choose(i)},label={Text(label)}) }
    }
}

@Composable private fun Preview(id:Int,style:Int,rounded:Boolean,motion:Int,lightCard:Boolean,glass:Boolean,transparency:Int,checked:Long) {
    val context=LocalContext.current
    val views=remember(id,style,rounded,motion,checked,lightCard,glass,transparency) {
        WidgetState.layoutViews(context,id,style,rounded,motion,WidgetState.access(context),
            lightCard=lightCard,glass=glass,transparency=transparency,previewWidth=300)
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
            },
                modifier=Modifier.padding(horizontal=16.dp).widthIn(max=330.dp).fillMaxWidth().height(74.dp))
        }
    }
}

class WidgetSettings:ComponentActivity() {
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val repo=(application as SubmarineApp).repository
        val p=WidgetState.prefs(this)
        val ids=WidgetState.ids(this)
        val requestedId=intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,AppWidgetManager.INVALID_APPWIDGET_ID)
        val id=requestedId.takeIf { it in ids }
        val previewId=id ?: ids.singleOrNull() ?: AppWidgetManager.INVALID_APPWIDGET_ID
        val widgetOnly=id!=null && intent.getBooleanExtra(EXTRA_WIDGET_ONLY,false)
        setContent {
            val state by repo.state.collectAsStateWithLifecycle()
            WidgetSettingsTheme(state,window) {
            var tab by rememberSaveable { mutableIntStateOf(if(id==null) 1 else 0) }
            var choices by remember { mutableStateOf(false) }
            var minutes by rememberSaveable { mutableIntStateOf(p.getInt("minutes",60)) }
            var style by rememberSaveable { mutableIntStateOf(WidgetState.layout(this,previewId)) }
            var lightCard by rememberSaveable { mutableStateOf(p.getBoolean("lightCard-$previewId",false)) }
            var glass by rememberSaveable { mutableStateOf(p.getBoolean("glass-$previewId",true)) }
            var rounded by rememberSaveable { mutableStateOf(p.getBoolean("rounded-$previewId",true)) }
            var motion by rememberSaveable { mutableIntStateOf(p.getInt("motion",1)) }
            var transparency by rememberSaveable { mutableFloatStateOf(p.getInt("transparency",10).toFloat()) }
            var widgetTransparency by rememberSaveable {
                mutableFloatStateOf(p.getInt("transparency-$previewId",p.getInt("transparency",10)).toFloat())
            }
            var tap by rememberSaveable { mutableStateOf(p.getString("tap-$id",if(style==3) "settings" else "open")!!) }
            var checked by remember { mutableLongStateOf(p.getLong("checked",0)) }
            DisposableEffect(p) {
                val listener=SharedPreferences.OnSharedPreferenceChangeListener { prefs,k -> if(k=="checked") checked=prefs.getLong(k,0) }
                p.registerOnSharedPreferenceChangeListener(listener)
                onDispose { p.unregisterOnSharedPreferenceChangeListener(listener) }
            }
            Surface(Modifier.fillMaxSize()) { Column(Modifier.systemBarsPadding()) {
                Text(stringResource(LocalizedStrings.ui_communication_widget),Modifier.padding(start=20.dp,top=12.dp,bottom=8.dp),style=MaterialTheme.typography.headlineSmall)
                if(id!=null && !widgetOnly) TabRow(selectedTabIndex=tab) {
                    listOf(R.string.widget_this_widget,R.string.widget_all_widgets).forEachIndexed { i,label ->
                        Tab(selected=tab==i,onClick={tab=i},text={Text(stringResource(label))})
                    }
                }
                Crossfade(tab,Modifier.weight(1f),label="Widget settings page") { page ->
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        if(previewId!=AppWidgetManager.INVALID_APPWIDGET_ID)
                            Preview(previewId,style,rounded,motion,lightCard,glass,
                                (if(page==0) widgetTransparency else transparency).roundToInt(),checked)
                        Surface(shape=RoundedCornerShape(20.dp),color=MaterialTheme.colorScheme.surfaceContainer) {
                            Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                                if(page==0) {
                                    Options("Вид на рабочем столе",styles,style) { style=it }
                                    if(style==3) Text(stringResource(LocalizedStrings.ui_submarine_and_status_point_on_a_transparent),style=MaterialTheme.typography.bodySmall)
                                    if(style!=3) Options("Фон карточки",listOf("Тёмный","Светлый"),if(lightCard) 1 else 0) { lightCard=it==1 }
                                    Options("Подлодка",listOf(stringResource(R.string.ui_submarine_rounded),stringResource(R.string.ui_submarine_pixel)),if(rounded) 0 else 1) { rounded=it==0 }
                                    if(style!=3) {
                                        Options("Материал фона",listOf("Стеклянный","Обычный"),if(glass) 0 else 1) { glass=it==0 }
                                        Text(stringResource(LocalizedStrings.ui_background_transparency_1_s,widgetTransparency.roundToInt()))
                                        Slider(widgetTransparency,{widgetTransparency=it},valueRange=0f..100f)
                                    }
                                    HorizontalDivider()
                                    Options("При нажатии на виджет",taps.values.toList(),taps.keys.indexOf(tap)) { tap=taps.keys.elementAt(it) }
                                } else {
                                    if(id==null && ids.isEmpty()) {
                                        Text(stringResource(LocalizedStrings.ui_add_submarine_communication_from_the_list_of),
                                            style=MaterialTheme.typography.bodyMedium)
                                        val manager=AppWidgetManager.getInstance(this@WidgetSettings)
                                        if(manager.isRequestPinAppWidgetSupported) FilledTonalButton(onClick={
                                            manager.requestPinAppWidget(android.content.ComponentName(this@WidgetSettings,
                                                ConnectionWidget::class.java),null,null)
                                        }) { Text(stringResource(R.string.share_add_widget)) }
                                        HorizontalDivider(Modifier.padding(vertical=4.dp))
                                    } else if(id==null) {
                                        Box {
                                            FilledTonalButton(onClick={choices=true}) {
                                                Text(stringResource(R.string.widget_choose_widget))
                                            }
                                            FrostedDropdownMenu(choices,{choices=false}) {
                                                ids.forEachIndexed { index,widgetId ->
                                                    DropdownMenuItem(text={ Text("${index+1} · ${styles[WidgetState.layout(this@WidgetSettings,widgetId)]}") },
                                                        onClick={
                                                            choices=false
                                                            startActivity(Intent(this@WidgetSettings,WidgetSettings::class.java)
                                                                .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,widgetId)
                                                                .putExtra(EXTRA_WIDGET_ONLY,true))
                                                        })
                                                }
                                            }
                                        }
                                        HorizontalDivider(Modifier.padding(vertical=4.dp))
                                    }
                                    val intervals=listOf(0,30,60,180)
                                    Options("Проверять доступность",listOf("Вручную","30 минут","1 час","3 часа"),intervals.indexOf(minutes)) { minutes=intervals[it] }
                                    if(ids.isNotEmpty()) FilledTonalButton(onClick={WidgetState.refresh(this@WidgetSettings)}) { Text(stringResource(LocalizedStrings.ui_update_status)) }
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
                        p.edit().apply {
                            if(!widgetOnly) putInt("minutes",minutes).putInt("motion",motion).putInt("transparency",transparency.roundToInt())
                            if(id!=null) putInt("layout-$id",style).putBoolean("rounded-$id",rounded)
                                .putBoolean("lightCard-$id",lightCard).putBoolean("glass-$id",glass).putString("tap-$id",tap)
                                .putInt("transparency-$id",widgetTransparency.roundToInt())
                        }.apply()
                        WidgetState.schedule(this@WidgetSettings); WidgetState.draw(this@WidgetSettings); finish()
                    },modifier=Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=8.dp)) { Text(stringResource(LocalizedStrings.ui_save)) }
                }
            } }
        } }
    }
}
