package app.submarine.ui

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.submarine.R
import app.submarine.SubmarineApp
import app.submarine.data.WeatherLocalCache
import app.submarine.net.*
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlin.math.roundToInt

private enum class WeatherView(val label:String) { DAY("День"), HOURS("Часы"), WEEK("Неделя"), MONTH("Месяц") }
private val weatherDate=DateTimeFormatter.ofPattern("EEE, d MMM",Locale.forLanguageTag("ru"))
private val weatherClock=DateTimeFormatter.ofPattern("HH:mm",Locale.ROOT)
private val weatherRefreshIntervals=listOf(0,5,10,15,30,60)

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun WeatherMacroDialog(profile:String,close:()->Unit,initialCity:WeatherCity?=null,
    screenBackdrop:ScrolledBackdrop?=LocalScrolledBackdrop.current,promptForSetup:Boolean=true,
    onWidgetCity:((WeatherCity)->Unit)?=null) = MacroPopupBackdrop(screenBackdrop) {
    val context=LocalContext.current
    val handler=LocalUriHandler.current
    val lifecycle=LocalLifecycleOwner.current.lifecycle
    val settings=remember(context) { context.getSharedPreferences("weather-macro",Context.MODE_PRIVATE) }
    val disk=(context.applicationContext as SubmarineApp).disk
    val cache=remember(context.applicationContext) { WeatherLocalCache(context.applicationContext) }
    val api=remember { WeatherApi() }
    var city by remember(profile,initialCity) { mutableStateOf(initialCity ?: settings.getString(profile,null)?.let {
        runCatching { Json.decodeFromString<WeatherCity>(it) }.getOrNull()
    }) }
    var choosing by remember { mutableStateOf(city==null && promptForSetup) }
    var autoMinutes by remember { mutableIntStateOf(settings.getInt("auto-minutes",15).takeIf { it in weatherRefreshIntervals } ?: 15) }
    var backupSettings by remember { mutableStateOf(false) }
    var view by remember { mutableStateOf(WeatherView.DAY) }
    var reload by remember { mutableIntStateOf(0) }
    var manual by remember { mutableStateOf(false) }
    val selected=city
    val cacheKey=selected?.id ?: -1L
    var entry by remember(cacheKey) { mutableStateOf<WeatherLocalCache.Entry?>(null) }
    var outlook by remember(selected) { mutableStateOf(emptyList<WeatherDay>()) }
    var loading by remember(cacheKey) { mutableStateOf(false) }
    var monthLoading by remember(selected) { mutableStateOf(false) }
    var weatherError by remember(cacheKey) { mutableStateOf<String?>(null) }
    var monthFailed by remember(selected) { mutableStateOf(false) }
    var diskMonth by remember(cacheKey) { mutableStateOf<DiskWeatherForecast?>(null) }
    suspend fun fromDisk(place:WeatherCity):WeatherLocalCache.Entry {
        val bytes=disk.weatherBackup("${place.id}.json",manual,(autoMinutes.takeIf { it>0 } ?: 15)*60)
        return runInterruptible(Dispatchers.IO) { cache.saveDisk(place,bytes) }
    }
    LaunchedEffect(selected,autoMinutes,lifecycle) {
        if(selected==null || autoMinutes==0) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while(true) {
                delay(autoMinutes*60_000L)
                if(!loading && !monthLoading) { manual=false; reload++ }
            }
        }
    }
    LaunchedEffect(cacheKey,reload) {
        if(selected==null) return@LaunchedEffect
        val saved=runInterruptible(Dispatchers.IO) { cache.read(selected) }
        if(entry==null) entry=saved
        if(reload==0 && saved!=null && !saved.fromDisk &&
            saved.forecast.updatedAt.plusSeconds((autoMinutes.takeIf { it>0 } ?: 15)*60L).isAfter(Instant.now())) return@LaunchedEffect
        loading=true
        weatherError=null
        try {
            val result=cache.refresh(selected,api) { disk.weatherBackup("${selected.id}.json",manual,(autoMinutes.takeIf { it>0 } ?: 15)*60) }
            entry=result.entry ?: entry
            if(result.failed) weatherError="Не удалось обновить прогноз. Проверьте подключение к Яндекс Диску."
        }
        finally { loading=false }
    }
    val showMonth=view==WeatherView.MONTH
    val diskSnapshot=entry?.takeIf { it.fromDisk }?.forecast
    LaunchedEffect(selected,reload,showMonth,loading,diskSnapshot) {
        if(selected==null || !showMonth || loading) return@LaunchedEffect
        if(diskSnapshot!=null) {
            diskMonth=diskSnapshot
            monthFailed=diskSnapshot.month.isEmpty()
            return@LaunchedEffect
        }
        if(reload==0 && entry?.forecast?.month?.isNotEmpty()==true) return@LaunchedEffect
        monthLoading=true
        monthFailed=false
        try {
            outlook=runInterruptible(Dispatchers.IO) {
                val doc=api.monthDocument(selected)
                parseWeatherMonth(doc).also { check(it.isNotEmpty()); cache.saveMonth(selected,doc) }
            }
            diskMonth=null
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) {
            try { diskMonth=fromDisk(selected).forecast.takeIf { it.month.isNotEmpty() } }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { diskMonth=null }
            monthFailed=diskMonth==null
        }
        finally { monthLoading=false }
    }
    val scroll=key(view,cacheKey) { rememberLazyListState() }
    val displayedForecast=entry?.forecast?.forecast
    val zone=(displayedForecast?.timezone ?: selected?.timezone)?.let { runCatching { ZoneId.of(it) }.getOrNull() }
    val localTime=LocalDateTime.now(zone ?: ZoneId.systemDefault())
    val today=localTime.toLocalDate()
    val days=displayedForecast?.days.orEmpty().filter { it.date>=today }
    val hours=displayedForecast?.hours.orEmpty().filter { it.time>=localTime.withMinute(0).withSecond(0).withNano(0) }
    FrostedAlertDialog(onDismissRequest=close,title={
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text(stringResource(R.string.weather_macro_title),Modifier.weight(1f))
            FilledTonalIconButton(onClick={backupSettings=true}) { Icon(Icons.Outlined.Settings,"Настройки погоды") }
            FilledTonalIconButton(enabled=selected!=null && !loading && !monthLoading,onClick={manual=true; reload++}) {
                Icon(Icons.Outlined.Refresh,"Обновить погоду")
            }
        }
    },text={
        Column(Modifier.fillMaxWidth().heightIn(max=530.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            FilledTonalButton(onClick={choosing=true},modifier=Modifier.fillMaxWidth(),
                contentPadding=PaddingValues(horizontal=12.dp,vertical=7.dp)) {
                Icon(Icons.Outlined.LocationOn,null,Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(selected?.name ?: "Выбрать город",fontWeight=FontWeight.Bold)
                    selected?.place?.takeIf(String::isNotBlank)?.let { Text(it,style=MaterialTheme.typography.labelSmall) }
                }
                Icon(Icons.Outlined.ExpandMore,null,Modifier.size(18.dp))
            }
            if(selected!=null) {
                (diskMonth?.takeIf { showMonth } ?: entry?.forecast)?.let { cached ->
                    val viaDisk=entry?.fromDisk==true || showMonth && diskMonth!=null
                    WeatherCard {
                        Row(Modifier.fillMaxWidth().padding(horizontal=10.dp,vertical=7.dp),
                            verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                            Icon(if(viaDisk) Icons.Outlined.CloudDownload else Icons.Outlined.Schedule,null,Modifier.size(18.dp))
                            Column {
                                Text(if(viaDisk) "Резерв · Яндекс Диск" else "Open-Meteo",style=MaterialTheme.typography.labelLarge)
                                val stamp=cached.updatedAt.atZone(zone ?: ZoneId.systemDefault())
                                Text("Обновлено ${stamp.format(weatherDate)} в ${stamp.format(weatherClock)}",
                                    style=MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                FlowRow(horizontalArrangement=Arrangement.spacedBy(5.dp)) {
                    WeatherView.entries.forEach { period ->
                        MacroFilterChip(selected=view==period,onClick={view=period},label={Text(period.label,maxLines=1)})
                    }
                }
                LazyColumn(Modifier.fillMaxWidth().weight(1f,fill=false).verticalEdgeFade(scroll),state=scroll,
                    contentPadding=PaddingValues(vertical=4.dp),verticalArrangement=Arrangement.spacedBy(7.dp)) {
                    if(loading || showMonth && monthLoading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                    if(weatherError!=null || showMonth && monthFailed) item {
                        Text(weatherError ?: "Прогноз на месяц временно недоступен",
                            color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodyMedium)
                    }
                    when(view) {
                        WeatherView.DAY -> {
                            displayedForecast?.current?.let { current -> item { WeatherCurrent(current) } }
                            days.firstOrNull { it.date==today }?.let { day -> item { WeatherDaily(day,"Сегодня") } }
                            val todayHours=hours.filter { it.time.toLocalDate()==today }
                            if(todayHours.isNotEmpty()) item {
                                Text("Ближайшие часы",style=MaterialTheme.typography.titleSmall,modifier=Modifier.padding(top=4.dp))
                            }
                            if(todayHours.isNotEmpty()) item { WeatherHourlyRibbon(todayHours,false) }
                        }
                        WeatherView.HOURS -> item { WeatherHourlyRibbon(hours.take(48),true) }
                        WeatherView.WEEK -> items(days.take(7),key={it.date.toString()}) { WeatherDaily(it) }
                        WeatherView.MONTH -> {
                            val detail=days.take(7)
                            val detailedDates=detail.map { it.date }.toSet()
                            val extended=(diskMonth?.month ?: outlook.ifEmpty { entry?.forecast?.month.orEmpty() })
                                .filter { it.date>=today && it.date<today.plusDays(30) && it.date !in detailedDates }
                            items(detail,key={it.date.toString()}) { WeatherDaily(it) }
                            if(extended.isNotEmpty()) item {
                                Column(Modifier.padding(vertical=4.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                    Text("Долгосрочный прогноз",style=MaterialTheme.typography.titleSmall)
                                    Text("Средние значения модели ECMWF для района города. Точность снижается с каждым днём.",
                                        style=MaterialTheme.typography.bodySmall)
                                }
                            }
                            items(extended,key={it.date.toString()}) { WeatherDaily(it) }
                        }
                    }
                }
            }
        }
    },confirmButton={FilledTonalButton(onClick=close) { Text(stringResource(R.string.ui_close)) }},
        dismissButton={FilledTonalButton(onClick={handler.openUri("https://open-meteo.com/")}) { Text("Open-Meteo") }})
    if(choosing) WeatherCityDialog(api,selected?.name.orEmpty(),
        fromDisk={ query -> parseDiskWeatherCities(disk.weatherBackup("cities.json"),query) },close={choosing=false}) { place ->
        city=place
        if(onWidgetCity!=null) onWidgetCity(place)
        else {
            settings.edit().putString(profile,Json.encodeToString(WeatherCity.serializer(),place)).apply()
            app.submarine.widget.MacroWidgetState.weatherCityChanged(context)
        }
        choosing=false
    }
    if(backupSettings) WeatherBackupDialog(autoMinutes,close={backupSettings=false},onSaved={ minutes ->
        autoMinutes=minutes
        settings.edit().putInt("auto-minutes",minutes).apply()
    })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable private fun WeatherBackupDialog(current:Int,close:()->Unit,onSaved:(Int)->Unit) {
    FrostedAlertDialog(onDismissRequest=close,title={Text("Настройки погоды")},text={
        Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("Проверять прогноз, пока открыт макрос",style=MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                weatherRefreshIntervals.forEach { minute ->
                    MacroFilterChip(current==minute,onClick={onSaved(minute)},label={Text(if(minute==0) "Вручную" else "$minute мин")})
                }
            }
            HorizontalDivider()
            Text("Резерв на Яндекс Диске",style=MaterialTheme.typography.titleSmall)
            Text("Если Open-Meteo недоступен, макрос читает кэш из папки приложения. Для обновления устаревшего прогноза он отправляет запрос роутеру.")
        }
    },confirmButton={FilledTonalButton(onClick=close) { Text(stringResource(R.string.ui_close)) }})
}

@Composable internal fun WeatherCityDialog(api:WeatherApi,initial:String,fromDisk:suspend (String)->List<WeatherCity>,close:()->Unit,choose:(WeatherCity)->Unit) {
    var input by remember { mutableStateOf(initial) }
    val query=input.trim()
    var results by remember(query) { mutableStateOf(emptyList<WeatherCity>()) }
    var loading by remember(query) { mutableStateOf(false) }
    var failed by remember(query) { mutableStateOf(false) }
    var complete by remember(query) { mutableStateOf(false) }
    var cached by remember(query) { mutableStateOf(false) }
    val language=Locale.getDefault().language.ifBlank { "ru" }
    val scroll=rememberLazyListState()
    LaunchedEffect(query,language) {
        if(query.length<2) return@LaunchedEffect
        delay(400)
        loading=true
        try { results=runInterruptible(Dispatchers.IO) { api.cities(query,language) } }
        catch(e:CancellationException) { throw e }
        catch(_:Exception) {
            try { results=fromDisk(query); cached=true }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { failed=true }
        }
        finally { loading=false; complete=true }
    }
    FrostedAlertDialog(onDismissRequest=close,title={Text("Выбрать город")},text={
        Column(Modifier.fillMaxWidth().heightIn(max=410.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            OutlinedTextField(input,{input=it.take(100)},modifier=Modifier.fillMaxWidth(),singleLine=true,
                label={Text("Город")},leadingIcon={Icon(Icons.Outlined.Search,null)},shape=RoundedCornerShape(18.dp))
            if(loading) LinearProgressIndicator(Modifier.fillMaxWidth())
            if(failed) Text("Поиск недоступен. Проверьте подключение к интернету.",color=MaterialTheme.colorScheme.error)
            if(complete && !failed && results.isEmpty()) Text("Города не найдены")
            LazyColumn(Modifier.fillMaxWidth().weight(1f,fill=false).verticalEdgeFade(scroll),state=scroll,
                verticalArrangement=Arrangement.spacedBy(5.dp)) {
                items(results,key={it.id}) { city ->
                    FilledTonalButton(onClick={choose(city)},modifier=Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth()) {
                            Text(city.name,fontWeight=FontWeight.Bold)
                            if(city.place.isNotBlank()) Text(city.place,style=MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            Text(if(cached) "Города из кэша Яндекс Диска" else "Поиск городов · Open-Meteo и GeoNames",style=MaterialTheme.typography.labelSmall)
        }
    },confirmButton={FilledTonalButton(onClick=close) { Text(stringResource(android.R.string.cancel)) }})
}

@Composable private fun WeatherCurrent(current:WeatherNow) {
    WeatherCard(featured=true) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            val (icon,label)=weatherCondition(current.code,current.daylight)
            Column(Modifier.weight(1f)) {
                Text("Сейчас",style=MaterialTheme.typography.labelMedium)
                Text(weatherDegrees(current.temperature),style=MaterialTheme.typography.displaySmall,fontWeight=FontWeight.Bold)
                Text(label,style=MaterialTheme.typography.titleSmall)
            }
            Icon(icon,null,Modifier.size(48.dp))
        }
        val details=listOfNotNull(current.feelsLike?.let { "Ощущается ${weatherDegrees(it)}" },
            current.humidity?.let { "Влажность $it%" },current.wind?.let { "Ветер ${it.roundToInt()} км/ч" })
        if(details.isNotEmpty()) Text(details.joinToString(" · "),style=MaterialTheme.typography.bodySmall)
    }
}

@Composable private fun WeatherDaily(day:WeatherDay,title:String=day.date.format(weatherDate)) {
    WeatherCard {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            val (icon,label)=weatherCondition(day.code,true)
            if(day.code!=null) Icon(icon,null,Modifier.size(24.dp))
            Column(Modifier.weight(1f)) {
                Text(title,style=MaterialTheme.typography.titleSmall)
                val detail=listOfNotNull(label.takeIf { day.code!=null },day.chance?.let { "Осадки $it%" }
                    ?: day.rain?.let { "Осадки ${weatherAmount(it)} мм" })
                if(detail.isNotEmpty()) Text(detail.joinToString(" · "),style=MaterialTheme.typography.labelSmall)
            }
            TemperaturePair(day.high,day.low)
        }
    }
}

@Composable private fun WeatherHourlyRibbon(hours:List<WeatherHour>,withDate:Boolean) {
    val scroll=rememberLazyListState()
    val colors=MaterialTheme.colorScheme
    val fill=macroResultColor(false)
    LazyRow(Modifier.fillMaxWidth().horizontalEdgeFade(scroll),state=scroll,
        horizontalArrangement=Arrangement.spacedBy(6.dp),contentPadding=PaddingValues(horizontal=2.dp,vertical=4.dp)) {
        items(hours,key={it.time.toString()}) { hour ->
            val (icon,label)=weatherCondition(hour.code,hour.daylight)
            Surface(shape=RoundedCornerShape(14.dp),color=fill,contentColor=colors.onSurface,
                border=BorderStroke(1.dp,lerp(fill.copy(alpha=1f),colors.onSurface,.15f))) {
                Column(Modifier.widthIn(min=62.dp).padding(horizontal=8.dp,vertical=10.dp),
                    horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    if(withDate) Text(hour.time.format(DateTimeFormatter.ofPattern("dd.MM")),style=MaterialTheme.typography.labelSmall)
                    Text(hour.time.format(weatherClock),style=MaterialTheme.typography.labelMedium)
                    Text(weatherDegrees(hour.temperature),style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Bold)
                    Icon(icon,label,Modifier.size(24.dp))
                    Text(hour.chance?.let { "$it%" } ?: "—",style=MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable private fun TemperaturePair(high:Double?,low:Double?) {
    Column(horizontalAlignment=Alignment.End) {
        Text(weatherDegrees(high),style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Bold)
        if(low!=null) Text(weatherDegrees(low),style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable private fun WeatherCard(featured:Boolean=false,content:@Composable ColumnScope.()->Unit) {
    val colors=MaterialTheme.colorScheme
    val fill=macroResultColor(featured)
    val shape=RoundedCornerShape(18.dp)
    Surface(
        modifier=Modifier.fillMaxWidth().then(if(fill.alpha<1f) Modifier.popupBackdrop(shape) else Modifier),
        shape=shape,
        color=fill,
        contentColor=colors.onSurface,
        border=BorderStroke(1.dp,lerp(fill.copy(alpha=1f),colors.onSurface,.15f))
    ) {
        Column(Modifier.padding(12.dp),verticalArrangement=Arrangement.spacedBy(4.dp),content=content)
    }
}

private fun weatherDegrees(value:Double?)=value?.roundToInt()?.let { if(it>0) "+$it°" else "$it°" } ?: "—"
private fun weatherAmount(value:Double)=String.format(Locale.forLanguageTag("ru"),"%.1f",value)
private fun weatherCondition(code:Int?,daylight:Boolean):Pair<ImageVector,String> = when(code) {
    0 -> if(daylight) Icons.Outlined.WbSunny to "Ясно" else Icons.Outlined.DarkMode to "Ясно"
    1,2 -> Icons.Outlined.Cloud to "Переменная облачность"
    3 -> Icons.Outlined.Cloud to "Пасмурно"
    45,48 -> Icons.Outlined.Air to "Туман"
    51,53,55,56,57 -> Icons.Outlined.Grain to "Морось"
    61,63,65,66,67,80,81,82 -> Icons.Outlined.WaterDrop to "Дождь"
    71,73,75,77,85,86 -> Icons.Outlined.AcUnit to "Снег"
    89 -> Icons.Outlined.Grain to "Град"
    95,96,99 -> Icons.Outlined.Thunderstorm to "Гроза"
    else -> Icons.Outlined.CloudQueue to "Нет описания"
}
