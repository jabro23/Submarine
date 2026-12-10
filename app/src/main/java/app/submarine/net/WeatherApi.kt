package app.submarine.net

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Instant
import javax.net.ssl.HttpsURLConnection
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable internal data class WeatherCity(val id:Long,val name:String,val region:String,val country:String,
    val latitude:Double,val longitude:Double,val timezone:String?=null) {
    val place get()=listOf(region,country).filter { it.isNotBlank() && it!=name }.distinct().joinToString(" · ")
}

internal data class WeatherHour(val time:LocalDateTime,val temperature:Double?,val code:Int?,val chance:Int?,val daylight:Boolean)
internal data class WeatherDay(val date:LocalDate,val high:Double?,val low:Double?,val code:Int?,val chance:Int?,val rain:Double?)
internal data class WeatherNow(val time:LocalDateTime,val temperature:Double?,val feelsLike:Double?,val code:Int?,
    val humidity:Int?,val wind:Double?,val daylight:Boolean)
internal data class WeatherForecast(val timezone:String,val current:WeatherNow?,val hours:List<WeatherHour>,val days:List<WeatherDay>)
internal data class DiskWeatherForecast(val updatedAt:Instant,val forecast:WeatherForecast,val month:List<WeatherDay>)
internal class WeatherHttpError(val status:Int):IOException("Weather service unavailable")

internal class WeatherApi(private val get:(String,Map<String,String>)->JsonObject=::weatherGet) {
    fun cities(name:String,language:String):List<WeatherCity> = get("https://geocoding-api.open-meteo.com/v1/search",
        mapOf("name" to name,"language" to language,"count" to "12")).array("results").orEmpty().mapNotNull { item ->
        val city=item as? JsonObject ?: return@mapNotNull null
        val id=city.number("id")?.longOrNull ?: return@mapNotNull null
        val title=city.label("name") ?: return@mapNotNull null
        val latitude=city.number("latitude")?.doubleOrNull?.takeIf { it in -90.0..90.0 } ?: return@mapNotNull null
        val longitude=city.number("longitude")?.doubleOrNull?.takeIf { it in -180.0..180.0 } ?: return@mapNotNull null
        WeatherCity(id,title,city.label("admin1").orEmpty(),city.label("country").orEmpty(),latitude,longitude,city.label("timezone"))
    }

    fun forecast(city:WeatherCity):WeatherForecast = parseWeatherForecast(forecastDocument(city))

    fun forecastDocument(city:WeatherCity):JsonObject = get("https://api.open-meteo.com/v1/forecast",city.coordinates()+mapOf(
            "forecast_days" to "7",
            "current" to "temperature_2m,apparent_temperature,weather_code,relative_humidity_2m,wind_speed_10m,is_day",
            "hourly" to "temperature_2m,weather_code,precipitation_probability,is_day",
            "daily" to "temperature_2m_max,temperature_2m_min,weather_code,precipitation_probability_max,precipitation_sum"
        ))

    fun month(city:WeatherCity):List<WeatherDay> = parseWeatherMonth(monthDocument(city))

    fun monthDocument(city:WeatherCity):JsonObject = get("https://seasonal-api.open-meteo.com/v1/seasonal",
        city.coordinates()+mapOf("forecast_days" to "30","models" to "ecmwf_ec46",
            "daily" to "temperature_2m_max,temperature_2m_min,precipitation_sum"))

    private fun WeatherCity.coordinates()=mapOf("latitude" to latitude.toString(),"longitude" to longitude.toString(),"timezone" to "auto")
}

internal fun parseWeatherForecast(data:JsonObject):WeatherForecast {
        val current=data["current"] as? JsonObject
        val now=current?.label("time")?.let(::weatherTime)?.let { time ->
            WeatherNow(time,current.number("temperature_2m")?.doubleOrNull,current.number("apparent_temperature")?.doubleOrNull,
                current.number("weather_code")?.intOrNull,current.number("relative_humidity_2m")?.intOrNull,
                current.number("wind_speed_10m")?.doubleOrNull,current.number("is_day")?.intOrNull!=0)
        }
        val hourly=data["hourly"] as? JsonObject ?: throw IOException("Hourly forecast missing")
        val hours=hourly.array("time").orEmpty().mapIndexedNotNull { index,item ->
            val time=weatherTime((item as? JsonPrimitive)?.contentOrNull ?: return@mapIndexedNotNull null) ?: return@mapIndexedNotNull null
            WeatherHour(time,hourly.value("temperature_2m",index),hourly.value("weather_code",index)?.toInt(),
                hourly.value("precipitation_probability",index)?.toInt(),hourly.value("is_day",index)!=0.0)
        }
        val days=weatherDays(data,false)
        if(days.isEmpty()) throw IOException("Daily forecast missing")
        return WeatherForecast(data.label("timezone") ?: "UTC",now,hours,days)
}

internal fun parseWeatherMonth(data:JsonObject):List<WeatherDay> = weatherDays(data,true)

internal fun parseDiskWeather(bytes:ByteArray,city:WeatherCity,now:Instant=Instant.now()):DiskWeatherForecast {
    return parseDiskWeather(Json.parseToJsonElement(bytes.decodeToString()).jsonObject,city,now)
}

internal fun parseDiskWeather(snapshot:JsonObject,city:WeatherCity,now:Instant=Instant.now()):DiskWeatherForecast {
    require(snapshot.number("version")?.intOrNull==1 && snapshot.number("cityId")?.longOrNull==city.id)
    val timestamp=snapshot.number("updatedAt")?.longOrNull?.takeIf { it in (now.epochSecond-86_400)..(now.epochSecond+300) }
        ?: throw IOException("Weather forecast on Disk has expired")
    val data=snapshot["forecast"] as? JsonObject ?: throw IOException("Weather forecast on Disk missing")
    val monthTime=snapshot.number("monthUpdatedAt")?.longOrNull
    val month=(snapshot["month"] as? JsonObject)?.takeIf { monthTime!=null && monthTime in (now.epochSecond-259_200)..(now.epochSecond+300) }
        ?.let { runCatching { weatherDays(it,true) }.getOrNull() }.orEmpty()
    return DiskWeatherForecast(Instant.ofEpochSecond(timestamp),parseWeatherForecast(data),month)
}

internal fun parseDiskWeatherCities(bytes:ByteArray,query:String):List<WeatherCity> {
    val snapshot=Json.parseToJsonElement(bytes.decodeToString()).jsonObject
    require(snapshot.number("version")?.intOrNull==1)
    val cities=Json.decodeFromJsonElement<List<WeatherCity>>(snapshot["cities"] ?: JsonArray(emptyList()))
    val needle=query.trim().replace('ё','е',ignoreCase=true)
    return cities.filter { city ->
        city.id>0 && city.name.isNotBlank() && city.latitude in -90.0..90.0 && city.longitude in -180.0..180.0 &&
            "${city.name} ${city.place}".replace('ё','е',ignoreCase=true).contains(needle,ignoreCase=true)
    }.distinctBy { it.id }.take(12)
}

private fun weatherTime(value:String)=runCatching { LocalDateTime.parse(value) }.getOrNull()
private fun JsonObject.array(name:String)=get(name) as? JsonArray
private fun JsonObject.number(name:String)=get(name) as? JsonPrimitive
private fun JsonObject.label(name:String)=number(name)?.contentOrNull?.takeIf(String::isNotBlank)?.take(100)
private fun JsonObject.value(name:String,index:Int)=array(name)?.getOrNull(index)?.let(::weatherNumber)
private fun weatherNumber(value:JsonElement)=(value as? JsonPrimitive)?.doubleOrNull?.takeIf(Double::isFinite)

private fun weatherDays(data:JsonObject,ensemble:Boolean):List<WeatherDay> {
    val daily=data["daily"] as? JsonObject ?: throw IOException("Daily forecast missing")
    val variables=listOf("temperature_2m_max","temperature_2m_min","precipitation_sum")
    val members=if(ensemble) variables.associateWith { name ->
        daily.entries.filter { (key,value)-> (key==name || key.startsWith("${name}_member")) && value is JsonArray }
            .map { it.value as JsonArray }
    } else emptyMap()
    fun sample(name:String,index:Int):Double? {
        if(!ensemble) return daily.value(name,index)
        val values=members[name].orEmpty().mapNotNull { it.getOrNull(index)?.let(::weatherNumber) }
        return values.takeIf { it.isNotEmpty() }?.average()
    }
    return daily.array("time").orEmpty().mapIndexedNotNull { index,item ->
        val date=runCatching { LocalDate.parse((item as JsonPrimitive).content) }.getOrNull() ?: return@mapIndexedNotNull null
        val high=sample(variables[0],index)
        val low=sample(variables[1],index)
        if(high==null && low==null) return@mapIndexedNotNull null
        WeatherDay(date,high,low,if(ensemble) null else daily.value("weather_code",index)?.toInt(),
            if(ensemble) null else daily.value("precipitation_probability_max",index)?.toInt(),sample(variables[2],index))
    }
}

private fun weatherGet(endpoint:String,parameters:Map<String,String>):JsonObject {
    val args=parameters.entries.joinToString("&") { (name,value)->"$name=${URLEncoder.encode(value,"UTF-8")}" }
    val connection=URL("$endpoint?$args").openConnection() as HttpsURLConnection
    try {
        connection.connectTimeout=4_000
        connection.readTimeout=8_000
        connection.instanceFollowRedirects=false
        val status=connection.responseCode
        if(status!=200) throw WeatherHttpError(status)
        val text=connection.inputStream.use { input ->
            val output=ByteArrayOutputStream()
            val buffer=ByteArray(8192)
            while(true) {
                if(Thread.currentThread().isInterrupted) throw IOException("Weather request interrupted")
                val count=input.read(buffer)
                if(count<0) break
                if(output.size()+count>1_048_576) throw IOException("Weather response too large")
                output.write(buffer,0,count)
            }
            output.toString("UTF-8")
        }
        return Json.parseToJsonElement(text).jsonObject
    } finally { connection.disconnect() }
}
