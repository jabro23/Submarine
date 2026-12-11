package app.submarine.widget

import android.content.Context
import app.submarine.SubmarineApp
import app.submarine.core.VaultState
import app.submarine.data.TrainScheduleCache
import app.submarine.data.TrainStore
import app.submarine.data.WeatherLocalCache
import app.submarine.net.TrainApi
import app.submarine.net.TrainQuery
import app.submarine.net.WeatherApi
import app.submarine.net.WeatherCity
import app.submarine.net.nextTrainTrips
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

internal enum class MacroWidgetKind(val title:String) { TRAINS("Электрички"), WEATHER("Погода") }
@Serializable internal enum class MacroWidgetTheme { SYSTEM, DARK, LIGHT }
@Serializable internal enum class WeatherWidgetMode { NOW, HOURS, TODAY, DAYS }
@Serializable internal enum class MacroWidgetTextSize(val extraSp:Int) { COMPACT(0), LARGE(2), EXTRA_LARGE(4) }
internal val macroWidgetIntervals=listOf(0,15,30,60,120)

@Serializable internal data class MacroWidgetOptions(
    val minutes:Int=30,val theme:MacroWidgetTheme=MacroWidgetTheme.SYSTEM,val glass:Boolean=true,
    val softness:Int=65,val transparency:Int=24,val rowCount:Int=3,val city:WeatherCity?=null,
    val weatherMode:WeatherWidgetMode=WeatherWidgetMode.NOW,val fahrenheit:Boolean=false,
    val feelsLike:Boolean=true,val wind:Boolean=true,val precipitation:Boolean=true,
    val showSettings:Boolean=true,val glassButtons:Boolean=true,val textSize:MacroWidgetTextSize=MacroWidgetTextSize.LARGE,
    val buttonsAtBottom:Boolean=false
)

@Serializable internal data class MacroWidgetRow(val left:String,val right:String,val departure:Long=0,
    val leftTemperature:String?=null,val rightTemperature:String?=null,
    val leftWeather:WidgetWeatherIcon?=null,val rightWeather:WidgetWeatherIcon?=null)
@Serializable internal data class MacroWidgetCard(val place:String,val rows:List<MacroWidgetRow>,val updated:Long,
    val fromDisk:Boolean=false,val failed:Boolean=false)

internal fun MacroWidgetKind.enabled(state:VaultState)=when(this) {
    MacroWidgetKind.TRAINS -> state.trainMacro.enabled
    MacroWidgetKind.WEATHER -> state.weatherMacroEnabled
}

internal fun macroWeatherCity(context:Context,profile:String):WeatherCity? = context
    .getSharedPreferences("weather-macro",Context.MODE_PRIVATE).getString(profile,null)
    ?.let { runCatching { Json.decodeFromString<WeatherCity>(it) }.getOrNull() }

internal fun macroWidgetIdentity(context:Context,kind:MacroWidgetKind,profile:String,state:VaultState,options:MacroWidgetOptions):String {
    return when(kind) {
        MacroWidgetKind.TRAINS -> state.trainMacro.let { "$profile/${it.from?.code}/${it.to?.code}/${it.stationMode}/${it.transfers}" }
        MacroWidgetKind.WEATHER -> "weather-3/$profile/${(options.city ?: macroWeatherCity(context,profile))?.id}/${options.weatherMode}/${options.fahrenheit}/${options.feelsLike}/${options.wind}/${options.precipitation}"
    }
}

internal suspend fun trainWidgetCard(context:Context,state:VaultState,profile:String,network:Boolean,force:Boolean):MacroWidgetCard {
    val options=state.trainMacro
    val from=options.from
    val to=options.to.takeUnless { options.stationMode }
    if(from==null || !options.stationMode && (to==null || to.code==from.code))
        return MacroWidgetCard("Выберите станции в макросе «Электрички»",emptyList(),0)
    val place=listOfNotNull(from.name,to?.name).joinToString(" → ")
    return runInterruptible(Dispatchers.IO) {
        val now=System.currentTimeMillis()
        val store=TrainStore.get(context)
        val key=store.key(profile)
        if(key.isBlank()) return@runInterruptible MacroWidgetCard("Укажите API-ключ в макросе «Электрички»",emptyList(),0)
        val api=TrainApi()
        var failed=false
        fun schedule(date:LocalDate):TrainScheduleCache? {
            val query=TrainQuery(from.code,to?.code,date,options.transfers && !options.stationMode)
            val saved=store.schedule(query.cacheKey)
            if(!network || !force && saved!=null && now-saved.updated in 0L..15_000L) return saved
            return try { TrainScheduleCache(System.currentTimeMillis(),api.allDepartures(key,query)).also { store.saveSchedule(query.cacheKey,it) } }
            catch(e:CancellationException) { throw e }
            catch(_:Exception) { failed=true; saved }
        }
        val day=LocalDate.now()
        val first=schedule(day)
        val tomorrow=if(first!=null && first.rows.nextTrainTrips(now).size<3) schedule(day.plusDays(1)) else null
        val departures=(first?.rows.orEmpty()+tomorrow?.rows.orEmpty()).nextTrainTrips(now)
        val rows=departures.map { trip ->
            val time=trip.departureLabel.orEmpty()
            val arrival=trip.arrivalLabel?.let { "$time → $it" } ?: time
            MacroWidgetRow(arrival,trip.number?.let { "№ $it" } ?: trip.title,trip.departureInstant?.toEpochMilli() ?: 0L)
        }
        MacroWidgetCard(place,rows,first?.updated ?: tomorrow?.updated ?: 0L,failed=failed)
    }
}

internal suspend fun weatherWidgetCard(app:SubmarineApp,profile:String,options:MacroWidgetOptions,network:Boolean,force:Boolean):MacroWidgetCard {
    val city=options.city ?: macroWeatherCity(app,profile)
        ?: return MacroWidgetCard("Выберите город в настройках виджета",emptyList(),0)
    val cache=WeatherLocalCache(app)
    val saved=runInterruptible(Dispatchers.IO) { cache.read(city) }
    val recent=saved?.forecast?.updatedAt?.isAfter(Instant.now().minusSeconds(15))==true
    val loaded=if(network && (force || !recent)) cache.refresh(city,WeatherApi()) {
        app.disk.weatherBackup("${city.id}.json",force,(options.minutes.takeIf { it>0 } ?: 30)*60)
    } else WeatherLocalCache.Refresh(saved,false)
    val entry=loaded.entry ?: return MacroWidgetCard(city.name,emptyList(),0,failed=loaded.failed)
    val data=entry.forecast.forecast
    val zone=runCatching { ZoneId.of(data.timezone) }.getOrDefault(ZoneId.systemDefault())
    val local=LocalDateTime.now(zone)
    val units=if(options.fahrenheit) "°F" else "°C"
    fun degrees(value:Double?,unit:String=units)=value?.let { if(options.fahrenheit) it*1.8+32 else it }
        ?.roundToInt()?.let { "$it$unit" } ?: "—"
    fun falls(value:Int?)=value?.takeIf { options.precipitation }?.let { "Осадки $it%" }
    val today=data.days.firstOrNull { it.date==local.toLocalDate() }
    val rows=when(options.weatherMode) {
        WeatherWidgetMode.NOW -> buildList {
            data.current?.let { current ->
                val temperature=degrees(current.temperature)
                add(MacroWidgetRow(temperature,weatherWidgetCondition(current.code),leftTemperature=temperature,
                    leftWeather=widgetWeatherIcon(current.code,current.daylight)))
                if(options.feelsLike && current.feelsLike!=null) add(MacroWidgetRow("Ощущается",degrees(current.feelsLike)))
                if(options.wind && current.wind!=null) add(MacroWidgetRow("Ветер","${current.wind.roundToInt()} км/ч"))
            }
            falls(today?.chance)?.let { add(MacroWidgetRow(it,"")) }
        }
        WeatherWidgetMode.HOURS -> data.hours.asSequence().filter { it.time>=local.withMinute(0).withSecond(0).withNano(0) }.take(4).map { hour ->
            val temperature=degrees(hour.temperature)
            MacroWidgetRow(hour.time.format(DateTimeFormatter.ofPattern("HH:mm")),
                listOfNotNull(temperature,falls(hour.chance)).joinToString(" · "),rightTemperature=temperature,
                rightWeather=widgetWeatherIcon(hour.code,hour.daylight))
        }.toList()
        WeatherWidgetMode.TODAY -> today?.let { day ->
            val temperature="${degrees(day.high,"°")} / ${degrees(day.low)}"
            buildList {
                add(MacroWidgetRow(temperature,weatherWidgetCondition(day.code),leftTemperature=temperature,
                    leftWeather=widgetWeatherIcon(day.code)))
                falls(day.chance)?.let { add(MacroWidgetRow(it,"")) }
            }
        }.orEmpty()
        WeatherWidgetMode.DAYS -> weatherWidgetWeek(data.days,local.toLocalDate()) { degrees(it,"°") }
    }
    val title=if(options.weatherMode==WeatherWidgetMode.DAYS) "${city.name} · $units" else city.name
    return MacroWidgetCard(title,rows,entry.forecast.updatedAt.toEpochMilli(),entry.fromDisk,loaded.failed)
}

internal fun weatherWidgetWeek(days:List<app.submarine.net.WeatherDay>,today:LocalDate,degrees:(Double?)->String):List<MacroWidgetRow> {
    val dates=DateTimeFormatter.ofPattern("EE",java.util.Locale.getDefault())
    return days.filter { it.date>=today }.take(7).chunked(2).map { pair ->
        val first=pair.first()
        val second=pair.getOrNull(1)
        val left="${degrees(first.high)}/${degrees(first.low)}"
        val right=second?.let { "${degrees(it.high)}/${degrees(it.low)}" }
        MacroWidgetRow("${dates.format(first.date)} $left",second?.let { "${dates.format(it.date)} $right" }.orEmpty(),
            leftTemperature=left,rightTemperature=right,leftWeather=widgetWeatherIcon(first.code),
            rightWeather=widgetWeatherIcon(second?.code))
    }
}

private fun weatherWidgetCondition(code:Int?)=when(code ?: -1) {
    0 -> "Ясно"
    in 1..3 -> "Облачно"
    45,48 -> "Туман"
    in 51..67,in 80..82 -> "Дождь"
    in 71..77,85,86 -> "Снег"
    95,96,99 -> "Гроза"
    else -> "Сейчас"
}
