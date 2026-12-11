package app.submarine.net

import app.submarine.core.trainMinutes
import app.submarine.core.trainTime
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import kotlinx.serialization.Serializable

internal class TrainHttpError(val code:Int,val retryAt:Long?=null):IOException()

internal suspend fun <T> fetchTrainSchedule(retryTransient:Boolean,waitBeforeRetry:suspend ()->Unit={delay(800)},
    fetch:suspend ()->T):T = try {
    fetch()
} catch(e:IOException) {
    val transient=when(e) {
        is TrainHttpError -> e.code==408 || e.code in 500..599
        is SSLException -> false
        else -> true
    }
    if(!retryTransient || !transient) throw e
    waitBeforeRetry()
    fetch()
}
internal interface TrainHttp {
    fun <T> read(method:String,parameters:Map<String,String>,key:String,parse:(InputStream)->T):T
}

internal object YandexTrainHttp:TrainHttp {
    private val retryAt=AtomicLong()
    private val methods=setOf("stations_list","search","schedule","thread","copyright")
    override fun <T> read(method:String,parameters:Map<String,String>,key:String,parse:(InputStream)->T):T {
        require(method in methods && key.length in 1..160 && key.all { it in '!'..'~' })
        retryAt.get().takeIf { it>System.currentTimeMillis() }?.let { throw TrainHttpError(429,it) }
        val query=parameters.entries.joinToString("&") { (name,value)->"$name=${URLEncoder.encode(value,"UTF-8")}" }
        val url=URL("https://api.rasp.yandex-net.ru/v3.0/$method/?format=json&lang=ru_RU&$query")
        val connection=url.openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects=false
            connection.connectTimeout=12_000
            connection.readTimeout=20_000
            connection.setRequestProperty("Authorization",key)
            connection.setRequestProperty("Referer","http://app.submarine.yraspapp")
            val status=connection.responseCode
            if(status==429) {
                val now=System.currentTimeMillis()
                val wait=connection.getHeaderField("Retry-After")?.let { retry ->
                    retry.toLongOrNull()?.coerceIn(0,86_400)?.let { now+it*1000 }
                        ?: runCatching { ZonedDateTime.parse(retry,DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
                } ?: now+60_000
                retryAt.accumulateAndGet(wait.coerceAtLeast(now+1_000)) { current,next -> maxOf(current,next) }
                throw TrainHttpError(status,retryAt.get())
            }
            if(status!=200) throw TrainHttpError(status)
            val limit=if(method=="stations_list") 80_000_000L else 4_000_000L
            require(connection.contentLengthLong<=limit)
            connection.inputStream.use { input ->
                val bounded=object:FilterInputStream(input) {
                    private var count=0L
                    private fun record(amount:Int):Int {
                        if(amount>0) count+=amount
                        if(count>limit || Thread.currentThread().isInterrupted) throw IOException()
                        return amount
                    }
                    override fun read():Int=super.read().also { if(it>=0) record(1) }
                    override fun read(bytes:ByteArray,offset:Int,length:Int)=record(super.read(bytes,offset,length))
                }
                return parse(bounded)
            }
        } finally { connection.disconnect() }
    }
}

internal data class TrainQuery(val from:String,val to:String?,val date:LocalDate,val transfers:Boolean=false) {
    val method get()=if(to==null) "schedule" else "search"
    val cacheKey get()="$from/${to.orEmpty()}/$date/$transfers"
    fun parameters(offset:Int)=if(to==null) mapOf("station" to from,"date" to date.toString(),
        "event" to "departure","transport_types" to "suburban") else mapOf("from" to from,"to" to to,"date" to date.toString(),
        "transport_types" to "suburban","transfers" to transfers.toString(),"limit" to "100","offset" to offset.toString())
}

@Serializable internal data class TrainTrip(val uid:String?,val number:String?,val title:String,val carrier:String?,val departure:String?,
    val arrival:String?,val departurePlatform:String?,val arrivalPlatform:String?,val duration:Long?,val transfers:Boolean,
    val fare:String?,val stopsHint:String?,val legs:List<TrainTrip> = emptyList()) {
    val departureInstant get()=runCatching { OffsetDateTime.parse(departure).toInstant() }.getOrNull()
    val departureLabel get()=trainTime(departure)
    val arrivalLabel get()=trainTime(arrival)
}

internal fun List<TrainTrip>.nextTrainTrips(now:Long):List<TrainTrip> = asSequence()
    .mapNotNull { trip -> trip.departureInstant?.toEpochMilli()?.takeIf { it>=now }?.let { it to trip } }
    .sortedBy { it.first }.take(3).map { it.second }.toList()

@Serializable internal data class TrainStop(val code:String?,val name:String,val arrival:String?,val departure:String?,val seconds:Int?,val platform:String?)
internal data class TrainAttribution(val title:String,val url:String,val banner:String?)
internal data class TrainPage(val rows:List<TrainTrip>,val total:Int)

internal class TrainApi(private val http:TrainHttp=YandexTrainHttp) {
    fun allDepartures(key:String,query:TrainQuery):List<TrainTrip> {
        val first=schedule(key,query)
        return buildList {
            addAll(first.rows)
            if(query.to!=null) for(offset in 100 until minOf(first.total,500) step 100) {
                addAll(schedule(key,query,offset).rows)
            }
        }
    }
    private fun <T> get(method:String,parameters:Map<String,String>,key:String,parse:(JsonObject)->T):T =
        http.read(method,parameters,key) { parse(Json.parseToJsonElement(it.bufferedReader(Charsets.UTF_8).readText()).jsonObject) }

    fun <T> stations(key:String,parse:(InputStream)->T):T=http.read("stations_list",emptyMap(),key,parse)

    fun schedule(key:String,query:TrainQuery,offset:Int=0):TrainPage=get(query.method,query.parameters(offset),key) { json ->
        val rowKey=if(query.to==null) "schedule" else "segments"
        val entries=json[rowKey] as? JsonArray ?: throw IOException()
        val rows=entries.map { parseTrainTrip(it.jsonObject) }
        TrainPage(rows,json.obj("pagination")?.integer("total") ?: rows.size)
    }

    fun thread(key:String,uid:String,date:LocalDate):List<TrainStop> = get("thread",mapOf("uid" to uid,"date" to date.toString()),key) { json ->
        (json["stops"] as? JsonArray ?: throw IOException()).map {
            val stop=it.jsonObject
            val station=stop.obj("station") ?: throw IOException()
            TrainStop(station.string("code"),station.string("title").orEmpty(),stop.string("arrival"),
                stop.string("departure"),stop.integer("stop_time"),stop.string("platform"))
        }
    }

    fun copyright(key:String):TrainAttribution=get("copyright",emptyMap(),key) { json ->
        val item=json.obj("copyright") ?: throw IOException()
        val source=Regex("""src\s*=\s*["']([^"']+)["']""").find(item.string("logo_hd").orEmpty())?.groupValues?.get(1)
        val banner=source?.let { if(it.startsWith("//")) "https:$it" else it }?.takeIf {
            it.matches(Regex("https://yandex\\.st/rasp/media/apicc/[a-z_]+\\.html"))
        }
        val link=item.string("url")?.replaceFirst("http://","https://")?.takeIf {
            it=="https://rasp.yandex.ru/" || it=="https://rasp.yandex.ru"
        } ?: "https://rasp.yandex.ru/"
        TrainAttribution(item.string("text") ?: "Данные предоставлены сервисом Яндекс Расписания",link,banner)
    }
}

private fun JsonObject.obj(key:String)=get(key) as? JsonObject
private fun JsonObject.string(key:String)=(get(key) as? JsonPrimitive)?.takeUnless { it===JsonNull }?.contentOrNull
    ?.takeIf { it.isNotBlank() }?.take(512)
private fun JsonObject.integer(key:String)=(get(key) as? JsonPrimitive)?.intOrNull

internal fun parseTrainTrip(item:JsonObject):TrainTrip = parseTrainTrip(item,true)

private fun parseTrainTrip(item:JsonObject,includeLegs:Boolean):TrainTrip {
    val thread=item.obj("thread")
    val departure=item.string("departure")
    val arrival=item.string("arrival")
    val offers=item.obj("tickets_info")?.get("places") as? JsonArray
    val fare=offers?.firstNotNullOfOrNull { offer ->
        val place=offer as? JsonObject ?: return@firstNotNullOfOrNull null
        val price=place.obj("price") ?: return@firstNotNullOfOrNull null
        val whole=price.integer("whole") ?: return@firstNotNullOfOrNull null
        val cents=price.integer("cents") ?: 0
        val amount=if(cents>0) "$whole,${cents.toString().padStart(2,'0')}" else "$whole"
        listOfNotNull(amount,place.string("currency")).joinToString(" ")
    }
    val legs=if(includeLegs) (item["details"] as? JsonArray)?.take(20)?.mapNotNull { leg ->
        (leg as? JsonObject)?.takeIf { it.obj("thread")!=null }?.let { parseTrainTrip(it,false) }
    }.orEmpty() else emptyList()
    if(departure==null && arrival==null && legs.isEmpty()) throw IOException()
    return TrainTrip(thread?.string("uid"),thread?.string("number"),thread?.string("title")
        ?: listOfNotNull(item.obj("from")?.string("title"),item.obj("to")?.string("title")).joinToString(" → "),
        thread?.obj("carrier")?.string("title"),departure,arrival,item.string("departure_platform") ?: item.string("platform"),
        item.string("arrival_platform"),((item["duration"] as? JsonPrimitive)?.doubleOrNull?.div(60)?.toLong())
            ?: trainMinutes(departure,arrival),item.string("has_transfers")=="true" || legs.size>1,fare,item.string("stops"),legs)
}
