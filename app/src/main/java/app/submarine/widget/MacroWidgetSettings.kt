package app.submarine.widget

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.submarine.MainActivity
import app.submarine.SubmarineApp
import app.submarine.core.TrainCommand
import app.submarine.core.VaultState
import app.submarine.core.PopupGlassSource
import app.submarine.net.WeatherApi
import app.submarine.net.parseDiskWeatherCities
import app.submarine.ui.TrainMacroDialog
import app.submarine.ui.LocalBlurRadius
import app.submarine.ui.LocalGlassStyle
import app.submarine.ui.LocalPopupGlassSource
import app.submarine.ui.LocalWidgetMacroTransition
import app.submarine.ui.activeInterfaceBlur
import app.submarine.ui.forDevice
import app.submarine.ui.WeatherCityDialog
import app.submarine.ui.WeatherMacroDialog
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun MacroWidgetEntry(state:VaultState) {
    val context=LocalContext.current
    val manager=AppWidgetManager.getInstance(context)
    val enabled=MacroWidgetKind.entries.filter { it.enabled(state) }
    var installed by remember { mutableStateOf(emptyList<Pair<MacroWidgetKind,Int>>()) }
    var chooseWidget by remember { mutableStateOf(false) }
    LifecycleResumeEffect(context) {
        installed=MacroWidgetKind.entries.flatMap { kind -> MacroWidgetState.ids(context,kind).map { kind to it } }
        onPauseOrDispose {}
    }
    if(enabled.isEmpty() && installed.isEmpty()) return
    fun openSettings(id:Int) {
        context.startActivity(Intent(context,MacroWidgetSettings::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id))
    }
    Text("Виджеты макросов",style=MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        for(kind in enabled) {
            if(manager.isRequestPinAppWidgetSupported) FilledTonalButton(onClick={
                manager.requestPinAppWidget(MacroWidgetState.component(context,kind),null,null)
            }) { Text("Добавить · ${kind.title}") }
            else Text(kind.title,style=MaterialTheme.typography.labelLarge)
        }
        if(installed.isNotEmpty()) FilledTonalButton(onClick={
            if(installed.size==1) openSettings(installed.single().second) else chooseWidget=true
        }) { Text("Настроить виджеты") }
    }
    if(chooseWidget) AlertDialog(onDismissRequest={chooseWidget=false},title={Text("Настроить виджет")},
        text={
            Column(Modifier.heightIn(max=300.dp).verticalScroll(rememberScrollState())) {
                for((kind,id) in installed) {
                    val matching=installed.filter { it.first==kind }
                    val label=if(matching.size==1) kind.title else "${kind.title} · ${matching.indexOf(kind to id)+1}"
                    TextButton(onClick={chooseWidget=false; openSettings(id)}) { Text(label) }
                }
            }
        },confirmButton={TextButton(onClick={chooseWidget=false}) { Text("Закрыть") }})
    if(!manager.isRequestPinAppWidgetSupported) Text("Выберите виджет Submarine в меню рабочего стола.",style=MaterialTheme.typography.bodySmall)
}

class MacroWidgetLaunch:MacroWidgetSettings()

open class MacroWidgetSettings:ComponentActivity() {
    @OptIn(ExperimentalLayoutApi::class)
    override fun onCreate(savedInstanceState:Bundle?) {
        super.onCreate(savedInstanceState)
        val id=intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,AppWidgetManager.INVALID_APPWIDGET_ID)
        val kind=MacroWidgetState.kind(this,id) ?: run { finish(); return }
        val configuring=intent.action==AppWidgetManager.ACTION_APPWIDGET_CONFIGURE
        val fromHome=!configuring && intent.getStringExtra(EXTRA_MACRO_WIDGET_OPEN)==kind.name
        val app=application as SubmarineApp
        val repo=app.repository
        setResult(Activity.RESULT_CANCELED)
        enableEdgeToEdge()
        setContent {
            val state by repo.state.collectAsStateWithLifecycle()
            val ready by repo.ready.collectAsStateWithLifecycle()
            val signedOut by app.profileSession.signedOut.collectAsStateWithLifecycle()
            val lock by app.appLock.state.collectAsStateWithLifecycle()
            WidgetSettingsTheme(state,window) {
                var options by remember(id) { mutableStateOf(MacroWidgetState.options(this@MacroWidgetSettings,id)) }
                var chooseCity by remember { mutableStateOf(false) }
                var openMacro by remember { mutableStateOf(fromHome) }
                val permitted=ready && lock.ready && !lock.locked && !signedOut
                val city=if(permitted) options.city ?: macroWeatherCity(app,repo.identity.id) else null
                val train=options.train ?: state.trainMacro
                val enabled=permitted && kind.enabled(state)
                fun save() {
                    val selected=when(kind) {
                        MacroWidgetKind.TRAINS -> options.copy(train=train)
                        MacroWidgetKind.WEATHER -> options.copy(city=city)
                    }
                    MacroWidgetState.save(this@MacroWidgetSettings,id,selected)
                    if(configuring) setResult(Activity.RESULT_OK,Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id))
                    finish()
                }
                LaunchedEffect(ready,lock.ready,enabled) { if(ready && lock.ready && !enabled) openMacro=false }
                Surface(Modifier.fillMaxSize(),color=if(fromHome && openMacro) Color.Transparent else MaterialTheme.colorScheme.surface) {
                    if(!openMacro || !fromHome) Column(Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(20.dp),
                        verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        Text(kind.title,style=MaterialTheme.typography.headlineMedium)
                        WidgetPreview(this@MacroWidgetSettings,id,kind,options)
                        if(enabled) {
                            if(kind==MacroWidgetKind.WEATHER) {
                                Text("Город",style=MaterialTheme.typography.titleSmall)
                                FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                                    FilledTonalButton(onClick={chooseCity=true}) { Text(city?.name ?: "Выбрать город") }
                                    if(options.city!=null) TextButton(onClick={options=options.copy(city=macroWeatherCity(app,repo.identity.id))}) { Text("Город макроса") }
                                }
                                WidgetOptions("Прогноз",listOf("Сейчас","По часам","Сегодня","Неделя"),options.weatherMode.ordinal) {
                                    options=options.copy(weatherMode=WeatherWidgetMode.entries[it])
                                }
                                WidgetOptions("Температура",listOf("°C","°F"),if(options.fahrenheit) 1 else 0) { options=options.copy(fahrenheit=it==1) }
                                if(options.weatherMode==WeatherWidgetMode.NOW) {
                                    WidgetSwitch("Ощущается как",options.feelsLike) { options=options.copy(feelsLike=it) }
                                    WidgetSwitch("Ветер",options.wind) { options=options.copy(wind=it) }
                                    WidgetSwitch("Влажность",options.humidity) { options=options.copy(humidity=it) }
                                    WidgetSwitch("Мин. и макс. за день",options.dayRange) { options=options.copy(dayRange=it) }
                                }
                                if(options.weatherMode in listOf(WeatherWidgetMode.NOW,WeatherWidgetMode.TODAY))
                                    WidgetSwitch("Объём осадков",options.rainAmount) { options=options.copy(rainAmount=it) }
                                if(options.weatherMode!=WeatherWidgetMode.DAYS)
                                    WidgetSwitch("Вероятность осадков",options.precipitation) { options=options.copy(precipitation=it) }
                                else Text("Все семь дней в одной строке. Для крупного текста увеличьте ширину виджета.",style=MaterialTheme.typography.bodySmall)
                            } else {
                                Text(listOfNotNull(train.from?.name,train.to?.name.takeUnless { train.stationMode })
                                    .joinToString(" → ").ifBlank { "Выберите маршрут для этого виджета" })
                                FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                                    FilledTonalButton(onClick={openMacro=true}) { Text("Выбрать маршрут") }
                                    if(train.from!=null && train.to!=null && !train.stationMode)
                                        FilledTonalButton(onClick={options=options.copy(train=train.copy(from=train.to,to=train.from))}) { Text("Обратно") }
                                }
                                WidgetSwitch("Направление рейса",options.trainDirection) { options=options.copy(trainDirection=it) }
                                WidgetSwitch("Платформа",options.trainPlatform) { options=options.copy(trainPlatform=it) }
                                WidgetSwitch("Время в пути",options.trainDuration) { options=options.copy(trainDuration=it) }
                            }
                            if(kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.HOURS) {
                                WidgetOptions("Часов в строке",(3..6).map(Int::toString),options.rowCount.coerceIn(3,6)-3) { options=options.copy(rowCount=it+3) }
                                Text("Прогноз на 24 часа. Прокручивайте строки вверх и вниз.",style=MaterialTheme.typography.bodySmall)
                            } else if(kind==MacroWidgetKind.TRAINS || options.weatherMode==WeatherWidgetMode.TODAY)
                                WidgetOptions("Строки",if(kind==MacroWidgetKind.TRAINS) listOf("1","2","3") else (1..4).map(Int::toString),
                                    (options.rowCount-1).coerceIn(0,if(kind==MacroWidgetKind.TRAINS) 2 else 3)) { options=options.copy(rowCount=it+1) }
                            WidgetOptions("Автообновление",macroWidgetIntervals.map { if(it==0) "Вручную" else "$it мин" },
                                macroWidgetIntervals.indexOf(options.minutes)) { options=options.copy(minutes=macroWidgetIntervals[it]) }
                            Text("Android может отложить фоновое обновление. Кнопка ↻ запрашивает свежие данные вручную.",style=MaterialTheme.typography.bodySmall)
                        } else if(ready && lock.ready) {
                            Text(if(permitted) "Включите макрос в основных настройках Submarine." else "Откройте и разблокируйте Submarine, чтобы выбрать данные виджета.")
                            if(!permitted) FilledTonalButton(onClick={ startActivity(Intent(this@MacroWidgetSettings,MainActivity::class.java)) }) {
                                Text("Открыть Submarine")
                            }
                        }
                        HorizontalDivider()
                        WidgetOptions("Тема виджета",listOf("Системная","Тёмная","Светлая"),options.theme.ordinal) { options=options.copy(theme=MacroWidgetTheme.entries[it]) }
                        WidgetOptions("Акцент",listOf("Бирюза","Синий","Янтарь","Лиловый","Розовый","Зелёный"),options.accent.ordinal) {
                            options=options.copy(accent=WidgetAccent.entries[it])
                        }
                        val artworkChoices=if(kind==MacroWidgetKind.WEATHER) WidgetArtwork.entries else listOf(WidgetArtwork.NONE,WidgetArtwork.OCEAN)
                        WidgetOptions("Иллюстрация",artworkChoices.map { when(it) {
                            WidgetArtwork.NONE -> "Без картинки"
                            WidgetArtwork.WEATHER -> "По погоде"
                            WidgetArtwork.OCEAN -> "Океан Submarine"
                        } },artworkChoices.indexOf(options.artwork)) { options=options.copy(artwork=artworkChoices[it]) }
                        if(kind==MacroWidgetKind.WEATHER) {
                            WidgetSwitch("Живые эффекты погоды",options.liveWeather) { options=options.copy(liveWeather=it) }
                            if(options.liveWeather) Text("Движение дождя, снега, тумана и облаков. В ясную погоду видны лёгкие блики на иллюстрации.",
                                style=MaterialTheme.typography.bodySmall)
                        }
                        WidgetOptions("Фон",listOf("Стеклянный","Обычный"),if(options.glass) 0 else 1) { options=options.copy(glass=it==0) }
                        if(options.glass) {
                            Text("Прозрачность · ${options.transparency}%",style=MaterialTheme.typography.labelLarge)
                            Slider(options.transparency.toFloat(),{options=options.copy(transparency=it.roundToInt())},valueRange=0f..65f,steps=12)
                            Text("Размытие бликов · ${options.softness}%",style=MaterialTheme.typography.labelLarge)
                            Slider(options.softness.toFloat(),{options=options.copy(softness=it.roundToInt())},valueRange=0f..100f,steps=19)
                        }
                        WidgetOptions("Размер текста",listOf("Компактный","Крупный","Очень крупный"),options.textSize.ordinal) {
                            options=options.copy(textSize=MacroWidgetTextSize.entries[it])
                        }
                        WidgetOptions("Кнопки",listOf("Обычные","Стеклянные"),if(options.glassButtons) 1 else 0) { options=options.copy(glassButtons=it==1) }
                        WidgetOptions("Положение кнопок",listOf("Сверху","Снизу"),if(options.buttonsAtBottom) 1 else 0) {
                            options=options.copy(buttonsAtBottom=it==1)
                        }
                        WidgetSwitch("Показывать кнопку настроек",options.showSettings) { options=options.copy(showSettings=it) }
                        if(!options.showSettings) Text("Открыть настройки можно из раздела «Макросы» в Submarine.",style=MaterialTheme.typography.bodySmall)
                        Button(onClick=::save,modifier=Modifier.fillMaxWidth()) { Text("Готово") }
                    }
                    if(chooseCity && enabled) WeatherCityDialog(remember { WeatherApi() },city?.name.orEmpty(),
                        fromDisk={ query -> parseDiskWeatherCities(app.disk.weatherBackup("cities.json"),query) },close={chooseCity=false}) {
                        options=options.copy(city=it)
                        chooseCity=false
                    }
                    if(openMacro && enabled) {
                        val close={ if(this@MacroWidgetSettings is MacroWidgetLaunch) finishAndRemoveTask()
                            else if(fromHome) finish() else openMacro=false }
                        CompositionLocalProvider(LocalBlurRadius provides state.activeInterfaceBlur(),
                            LocalGlassStyle provides state.glassStyle.forDevice(),
                            LocalWidgetMacroTransition provides fromHome,
                            LocalPopupGlassSource provides if(fromHome) PopupGlassSource.SCREEN else state.popupGlassSource) {
                            when(kind) {
                                MacroWidgetKind.TRAINS -> TrainMacroDialog(repo,train,TrainCommand.OPEN,close=close,promptForSetup=!fromHome,
                                    onWidgetOptions={ updated ->
                                        options=options.copy(train=updated)
                                        if(fromHome) MacroWidgetState.save(this@MacroWidgetSettings,id,options)
                                    })
                                MacroWidgetKind.WEATHER -> WeatherMacroDialog(repo.identity.id,close=close,initialCity=city,promptForSetup=!fromHome,
                                    onWidgetCity={ place ->
                                        options=options.copy(city=place)
                                        if(fromHome) MacroWidgetState.save(this@MacroWidgetSettings,id,options)
                                    })
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun WidgetOptions(title:String,labels:List<String>,selected:Int,select:(Int)->Unit) {
    Text(title,style=MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
        labels.forEachIndexed { index,label -> FilterChip(selected==index,onClick={select(index)},label={Text(label)}) }
    }
}

@Composable private fun WidgetSwitch(label:String,value:Boolean,update:(Boolean)->Unit) {
    Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
        Text(label,Modifier.weight(1f))
        Switch(value,update)
    }
}

@Composable private fun WidgetPreview(context:Context,id:Int,kind:MacroWidgetKind,options:MacroWidgetOptions) {
    var weatherPreview by remember { mutableStateOf(WidgetWeatherIcon.PARTLY) }
    var dayPart by remember { mutableStateOf(WeatherDayPart.DAY) }
    val previewWeather=when {
        dayPart==WeatherDayPart.NIGHT && weatherPreview==WidgetWeatherIcon.SUN -> WidgetWeatherIcon.MOON
        dayPart==WeatherDayPart.NIGHT && weatherPreview==WidgetWeatherIcon.PARTLY -> WidgetWeatherIcon.PARTLY_NIGHT
        else -> weatherPreview
    }
    if(kind==MacroWidgetKind.WEATHER) {
        val conditions=listOf(WidgetWeatherIcon.SUN,WidgetWeatherIcon.PARTLY,WidgetWeatherIcon.CLOUD,WidgetWeatherIcon.RAIN,
            WidgetWeatherIcon.SNOW,WidgetWeatherIcon.FOG,WidgetWeatherIcon.STORM)
        WidgetOptions("Предпросмотр погоды",listOf("Ясно","Мало облаков","Пасмурно","Дождь","Снег","Туман","Гроза"),
            conditions.indexOf(weatherPreview)) { weatherPreview=conditions[it] }
        WidgetOptions("Время суток",listOf("Утро","День","Вечер","Ночь"),dayPart.ordinal) { dayPart=WeatherDayPart.entries[it] }
    }
    val sample=when(kind) {
        MacroWidgetKind.TRAINS -> MacroWidgetCard(options.train?.let { listOfNotNull(it.from?.name,it.to?.name.takeUnless { _ -> it.stationMode }).joinToString(" → ") }?.ifBlank { null } ?: "Станция отправления → Станция прибытия",listOf(
            MacroWidgetRow("10:24 → 10:56","№ 6402",detail=buildList { if(options.trainDirection) add("Лиски → Воронеж"); if(options.trainPlatform) add("Платф. 2"); if(options.trainDuration) add("32 мин") }.joinToString(" · ").ifBlank { null }),MacroWidgetRow("10:49 → 11:21","№ 6404"),MacroWidgetRow("11:13 → 11:47","№ 6406")),0)
        MacroWidgetKind.WEATHER -> {
            val unit=if(options.fahrenheit) "°F" else "°C"
            val temperature=if(options.fahrenheit) "+37$unit" else "+3$unit"
            val rows=when(options.weatherMode) {
                WeatherWidgetMode.NOW -> buildList {
                    add(weatherWidgetSummaryRow(temperature,previewWeather))
                    if(options.feelsLike) add(MacroWidgetRow("Ощущается","2$unit"))
                    if(options.wind) add(MacroWidgetRow("Ветер","12 км/ч"))
                    if(options.humidity) add(MacroWidgetRow("Влажность","78%"))
                    if(options.dayRange) add(MacroWidgetRow("Мин. / макс.","1° / 5°"))
                    if(options.rainAmount) add(MacroWidgetRow("Осадки за день","1,2 мм"))
                    if(options.precipitation) add(MacroWidgetRow("Вероятность осадков","20%"))
                }
                WeatherWidgetMode.HOURS -> (0..23).map { hour ->
                    val temp=if(options.fahrenheit) "${37+hour%8}°F" else "+${3+hour%5}°C"
                    val first=when(dayPart) {
                        WeatherDayPart.DAWN -> 6
                        WeatherDayPart.DAY -> 12
                        WeatherDayPart.DUSK -> 18
                        WeatherDayPart.NIGHT -> 0
                    }
                    val clock=(first+hour)%24
                    val daylight=clock in 8..17
                    MacroWidgetRow("%02d:00".format(clock),if(options.precipitation) "$temp · Осадки ${hour*5%100}%" else temp,
                        rightTemperature=temp,rightWeather=widgetWeatherIcon(listOf(0,2,3,61)[hour%4],daylight))
                }
                WeatherWidgetMode.TODAY -> buildList {
                    val range=if(options.fahrenheit) "41° / 34°F" else "+5° / +1°C"
                    add(weatherWidgetSummaryRow(range,previewWeather,20.takeIf { options.precipitation },
                        1.2.takeIf { options.rainAmount }))
                }
                WeatherWidgetMode.DAYS -> {
                    val today=java.time.LocalDate.now()
                    val codes=listOf(0,2,3,61,71,45,95)
                    val days=codes.mapIndexed { index,code -> app.submarine.net.WeatherDay(today.plusDays(index.toLong()),3.0+index,-2.0,code,null,null) }
                    weatherWidgetWeek(days,today) { value ->
                        value?.let { "${(if(options.fahrenheit) it*1.8+32 else it).roundToInt()}°" } ?: "—"
                    }
                }
            }
            val suffix=when(options.weatherMode) {
                WeatherWidgetMode.DAYS -> " · $temperature"
                WeatherWidgetMode.HOURS -> " · $unit"
                else -> ""
            }
            MacroWidgetCard((options.city?.name ?: "Город")+suffix,rows,0,weather=previewWeather,dayPart=dayPart)
        }
    }
    val views=remember(options,id,kind,weatherPreview,dayPart) { MacroWidgetState.views(context,id,kind,options,preview=sample) }
    AndroidView(factory={ host -> FrameLayout(host) },update={ host ->
        host.removeAllViews()
        val view=views.apply(host.context,host)
        host.addView(view,FrameLayout.LayoutParams(-1,-1))
        wrapMacroWidgetPreviewRows(view)
    },modifier=Modifier.fillMaxWidth().height(macroWidgetPreviewHeight(kind,options).dp).clip(RoundedCornerShape(20.dp))
        .background(Brush.linearGradient(listOf(Color(0xff466f84),Color(0xff243d58)))).padding(8.dp))
}

internal fun wrapMacroWidgetPreviewRows(view:android.view.View):android.widget.ScrollView? {
    val rows=view.findViewById<android.widget.LinearLayout>(app.submarine.R.id.macro_widget_preview_rows)
    if(rows.visibility!=android.view.View.VISIBLE) return null
    val parent=rows.parent as android.widget.LinearLayout
    val index=parent.indexOfChild(rows)
    val params=rows.layoutParams
    parent.removeView(rows)
    val scroll=android.widget.ScrollView(view.context).apply {
        isVerticalFadingEdgeEnabled=true
        isVerticalScrollBarEnabled=false
        setFadingEdgeLength((10*resources.displayMetrics.density).toInt())
        isNestedScrollingEnabled=true
        addView(rows,android.widget.FrameLayout.LayoutParams(-1,-2))
    }
    parent.addView(scroll,index,params)
    return scroll
}

internal fun macroWidgetPreviewHeight(kind:MacroWidgetKind,options:MacroWidgetOptions):Int =
    when {
        kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.HOURS -> 200
        kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.DAYS -> 210
        kind==MacroWidgetKind.WEATHER && options.weatherMode==WeatherWidgetMode.NOW -> {
            val facts=listOf(options.feelsLike,options.wind,options.humidity,options.dayRange,options.rainAmount,options.precipitation).count { it }
            if(facts<=3) 180 else 150+(facts+2)/3*66
        }
        kind==MacroWidgetKind.WEATHER -> maxOf(200,100+options.rowCount.coerceIn(1,4)*28)
        options.trainDirection || options.trainPlatform || options.trainDuration -> 245
        else -> 200
    }
