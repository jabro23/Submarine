package app.submarine.widget

import android.content.Context
import app.submarine.SubmarineApp
import app.submarine.core.VaultState
import app.submarine.core.TrainMacroOptions
import app.submarine.data.TrainScheduleCache
import app.submarine.data.TRAIN_RECENT_SCHEDULE_MS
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
@Serializable internal enum class WeatherDayPart { DAWN, DAY, DUSK, NIGHT }

internal fun weatherDayPart(time:LocalDateTime,hours:List<app.submarine.net.WeatherHour>,daylight:Boolean?=null):WeatherDayPart {
    val day=hours.filter { it.time.toLocalDate()==time.toLocalDate() }
    val first=day.firstOrNull { it.daylight }?.time
    val last=day.lastOrNull { it.daylight }?.time
    if(first!=null && last!=null && day.any { !it.daylight } && first!=last) {
        return when {
            time>=first.minusHours(1) && time<first.plusHours(2) -> WeatherDayPart.DAWN
            time>=last.minusHours(1) && time<last.plusHours(2) -> WeatherDayPart.DUSK
            time>=first && time<last.plusHours(1) -> WeatherDayPart.DAY
            else -> WeatherDayPart.NIGHT
        }
    }
    val hour=time.hour
    val light=day.firstOrNull { it.time.hour==hour }?.daylight ?: daylight
    return when {
        hour in 5..8 -> if(light==false && day.isNotEmpty()) WeatherDayPart.NIGHT else WeatherDayPart.DAWN
        hour in 17..20 -> if(light==false && day.isNotEmpty()) WeatherDayPart.NIGHT else WeatherDayPart.DUSK
        light==true || light==null && hour in 9..16 -> WeatherDayPart.DAY
        else -> WeatherDayPart.NIGHT
    }
}
@Serializable internal enum class WidgetArtwork { NONE, WEATHER, OCEAN }
@Serializable internal enum class WidgetAccent(val dark:Int,val light:Int) {
    AQUA(0xff8fe6e2.toInt(),0xff126470.toInt()),
    BLUE(0xffa4caff.toInt(),0xff2356a5.toInt()),
    AMBER(0xffffd18a.toInt(),0xff875000.toInt()),
    VIOLET(0xffd9b8ff.toInt(),0xff694096.toInt()),
    ROSE(0xffffb9ce.toInt(),0xff9d375b.toInt()),
    GREEN(0xffb7e5a1.toInt(),0xff316e26.toInt())
}
internal val macroWidgetIntervals=listOf(0,15,30,60,120)

@Serializable internal data class MacroWidgetOptions(
    val minutes:Int=30,val theme:MacroWidgetTheme=MacroWidgetTheme.SYSTEM,val glass:Boolean=true,
    val softness:Int=65,val transparency:Int=24,val rowCount:Int=3,val city:WeatherCity?=null,
    val weatherMode:WeatherWidgetMode=WeatherWidgetMode.NOW,val fahrenheit:Boolean=false,
    val feelsLike:Boolean=true,val wind:Boolean=true,val precipitation:Boolean=true,
    val showSettings:Boolean=true,val glassButtons:Boolean=true,val textSize:MacroWidgetTextSize=MacroWidgetTextSize.LARGE,
    val buttonsAtBottom:Boolean=false,
    val train:TrainMacroOptions?=null,val humidity:Boolean=false,val dayRange:Boolean=false,val rainAmount:Boolean=false,
    val trainDirection:Boolean=false,val trainPlatform:Boolean=false,val trainDuration:Boolean=false,
    val artwork:WidgetArtwork=WidgetArtwork.NONE,val accent:WidgetAccent=WidgetAccent.AQUA,val liveWeather:Boolean=false
)

@Serializable internal data class MacroWidgetRow(val left:String,val right:String,val departure:Long=0,
    val leftTemperature:String?=null,val rightTemperature:String?=null,
    val leftWeather:WidgetWeatherIcon?=null,val rightWeather:WidgetWeatherIcon?=null,val detail:String?=null)
@Serializable internal data class MacroWidgetCard(val place:String,val rows:List<MacroWidgetRow>,val updated:Long,
    val fromDisk:Boolean=false,val failed:Boolean=false,val weather:WidgetWeatherIcon?=null,
    val dayPart:WeatherDayPart=WeatherDayPart.DAY,val nextArtworkAt:Long=0)

internal fun MacroWidgetKind.enabled(state:VaultState)=when(this) {
    MacroWidgetKind.TRAINS -> state.trainMacro.enabled
    MacroWidgetKind.WEATHER -> state.weatherMacroEnabled
}

internal fun macroWeatherCity(context:Context,profile:String):WeatherCity? = context
    .getSharedPreferences("weather-macro",Context.MODE_PRIVATE).getString(profile,null)
    ?.let { runCatching { Json.decodeFromString<WeatherCity>(it) }.getOrNull() }

internal fun macroWidgetIdentity(context:Context,kind:MacroWidgetKind,profile:String,state:VaultState,options:MacroWidgetOptions):String {
    return when(kind) {
        MacroWidgetKind.TRAINS -> (options.train ?: state.trainMacro).let { "$profile/${it.from?.code}/${it.to?.code}/${it.stationMode}/${it.transfers}/${options.trainDirection}/${options.trainPlatform}/${options.trainDuration}" }
        MacroWidgetKind.WEATHER -> {
            val version=if(options.weatherMode==WeatherWidgetMode.DAYS) "weather-10" else "weather-9"
            val format="$version/${options.humidity}/${options.dayRange}/${options.rainAmount}"
            "$format/$profile/${(options.city ?: macroWeatherCity(context,profile))?.id}/${options.weatherMode}/${options.fahrenheit}/${options.feelsLike}/${options.wind}/${options.precipitation}"
        }
    }
}

internal suspend fun trainWidgetCard(context:Context,state:VaultState,profile:String,network:Boolean,force:Boolean,widget:MacroWidgetOptions=MacroWidgetOptions()):MacroWidgetCard {
    val options=widget.train ?: state.trainMacro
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
            if(!network || !force && saved!=null && now-saved.updated in 0L..TRAIN_RECENT_SCHEDULE_MS) return saved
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
            val detail=buildList {
                if(widget.trainDirection && trip.title.isNotBlank()) add(trip.title)
                if(widget.trainPlatform) trip.departurePlatform?.takeIf { it.isNotBlank() }?.let { add("Платф. $it") }
                if(widget.trainDuration) trip.duration?.let { add("${it/60} мин") }
            }.joinToString(" · ").ifBlank { null }
            MacroWidgetRow(arrival,trip.number?.let { "№ $it" } ?: trip.title,
                trip.departureInstant?.toEpochMilli() ?: 0L,detail=detail)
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
                add(weatherWidgetSummaryRow(temperature,widgetWeatherIcon(current.code,current.daylight)))
                if(options.feelsLike && current.feelsLike!=null) add(MacroWidgetRow("Ощущается",degrees(current.feelsLike)))
                if(options.wind && current.wind!=null) add(MacroWidgetRow("Ветер","${current.wind.roundToInt()} км/ч"))
                if(options.humidity && current.humidity!=null) add(MacroWidgetRow("Влажность","${current.humidity}%"))
                if(options.dayRange && today!=null) add(MacroWidgetRow("Мин. / макс.","${degrees(today.low,"°")} / ${degrees(today.high)}"))
                if(options.rainAmount && today?.rain!=null) add(MacroWidgetRow("Осадки за день","${today.rain} мм"))
            }
            today?.chance?.takeIf { options.precipitation }?.let { add(MacroWidgetRow("Вероятность осадков","$it%")) }
        }
        WeatherWidgetMode.HOURS -> data.hours.asSequence().filter { it.time>=local.withMinute(0).withSecond(0).withNano(0) }.take(24).map { hour ->
            val temperature=degrees(hour.temperature)
            MacroWidgetRow(hour.time.format(DateTimeFormatter.ofPattern("HH:mm")),
                listOfNotNull(temperature,falls(hour.chance)).joinToString(" · "),rightTemperature=temperature,
                rightWeather=widgetWeatherIcon(hour.code,hour.daylight))
        }.toList()
        WeatherWidgetMode.TODAY -> today?.let { day ->
            val temperature="${degrees(day.high,"°")} / ${degrees(day.low)}"
            buildList {
                add(weatherWidgetSummaryRow(temperature,widgetWeatherIcon(day.code),day.chance.takeIf { options.precipitation },
                    day.rain.takeIf { options.rainAmount }))
            }
        }.orEmpty()
        WeatherWidgetMode.DAYS -> weatherWidgetWeek(data.days,local.toLocalDate()) { degrees(it,"°") }
    }
    val title=when(options.weatherMode) {
        WeatherWidgetMode.DAYS -> data.current?.temperature?.let { "${city.name} · ${degrees(it)}" } ?: city.name
        WeatherWidgetMode.HOURS -> "${city.name} · $units"
        else -> city.name
    }
    val period=weatherDayPart(local,data.hours,data.current?.daylight)
    val nextChange=(1..30).asSequence().map { local.withMinute(0).withSecond(0).withNano(0).plusHours(it.toLong()) }
        .firstOrNull { weatherDayPart(it,data.hours)!=period }
        ?.atZone(zone)?.toInstant()?.toEpochMilli() ?: System.currentTimeMillis()+6*60*60_000L
    val condition=if(options.weatherMode==WeatherWidgetMode.TODAY) today?.code ?: data.current?.code else data.current?.code
    val weather=widgetWeatherIcon(condition,period!=WeatherDayPart.NIGHT)
    return MacroWidgetCard(title,rows,entry.forecast.updatedAt.toEpochMilli(),entry.fromDisk,loaded.failed,weather,period,nextChange)
}

internal fun weatherWidgetWeek(days:List<app.submarine.net.WeatherDay>,today:LocalDate,degrees:(Double?)->String):List<MacroWidgetRow> {
    val dates=DateTimeFormatter.ofPattern("EE",java.util.Locale.getDefault())
    return days.filter { it.date>=today }.take(7).map { day ->
        val temperature="${degrees(day.high)} / ${degrees(day.low)}"
        MacroWidgetRow(dates.format(day.date),temperature,rightTemperature=temperature,rightWeather=widgetWeatherIcon(day.code),
            detail=day.date.format(DateTimeFormatter.ofPattern("dd.MM")))
    }
}

internal fun weatherWidgetSummaryRow(temperature:String,weather:WidgetWeatherIcon?,precipitation:Int?=null,
    rainAmount:Double?=null):MacroWidgetRow {
    val condition=when(weather) {
        WidgetWeatherIcon.SUN,WidgetWeatherIcon.MOON -> "Ясно"
        null -> "Прогноз"
        else -> weather.description
    }
    val subtitle=if(precipitation!=null) "Осадки $precipitation% (${condition.lowercase()})" else condition
    val detail=rainAmount?.let { amount ->
        val number=java.text.NumberFormat.getNumberInstance().apply { maximumFractionDigits=1 }.format(amount)
        "За день · $number мм"
    }
    return MacroWidgetRow(temperature,subtitle,leftTemperature=temperature,leftWeather=weather,detail=detail)
}
