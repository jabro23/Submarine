package app.submarine.core

import java.time.Duration
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.Serializable

private val trainStationCode=Regex("s[0-9]{1,14}")
internal val trainSearchSeparators=" \t\r\n\u00a0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200a\u202f\u205f\u3000-‐‑‒–—―−"
internal val trainWarningMinutes=(5..40 step 5).toList()

@Serializable data class TrainReminderSettings(val minutes:Set<Int> = setOf(10),val sound:Boolean=true,val vibration:Boolean=true) {
    internal fun valid()=minutes.all { it in trainWarningMinutes }
}

@Serializable data class TrainStation(val code:String,val name:String,val city:String="",val region:String="",val country:String="") {
    fun valid()=trainStationCode.matches(code) && name.isNotBlank() &&
        listOf(name,city,region,country).all { it.length<=160 }
    val place get()=listOf(city,region,country).filter { it.isNotBlank() }.distinct().joinToString(" · ")
}

@Serializable data class TrainRoute(val from:TrainStation,val to:TrainStation)
@Serializable data class TrainMacroOptions(
    val enabled:Boolean=false,val command:String="/train",val refreshMinutes:Int=15,
    val stationMode:Boolean=false,val upcoming:Boolean=true,val transfers:Boolean=false,
    val from:TrainStation?=null,val to:TrainStation?=null,val country:String="",val region:String="",val city:String="",
    val recent:List<TrainStation> = emptyList(),val stations:List<TrainStation> = emptyList(),
    val routes:List<TrainRoute> = emptyList(),
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val whiteScheduleBackground:Boolean=false,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val reminders:TrainReminderSettings=TrainReminderSettings()
) {
    internal fun valid()=command.matches(Regex("/[a-z][a-z0-9_-]{0,23}")) && refreshMinutes in TRAIN_REFRESH_RATES && reminders.valid() &&
        listOf(country,region,city).all { it.length<=160 } && recent.size<=12 && stations.size<=20 && routes.size<=20 &&
        (listOfNotNull(from,to)+recent+stations+routes.flatMap { listOf(it.from,it.to) }).all(TrainStation::valid)
}

internal val TRAIN_REFRESH_RATES=listOf(-1,0,5,10,15,30,60)
internal val TRAIN_VARIABLES=setOf("train","train_next","train_number","train_departure","train_arrival",
    "train_platform","train_route","train_duration","train_updated")
internal enum class TrainCommand { OPEN, TODAY, TOMORROW, NEXT, BACK, UPDATE }
internal fun TrainMacroOptions.match(text:String):TrainCommand? {
    if(!enabled) return null
    val parts=text.trim().split(Regex("[ \\t]+"))
    if(parts.firstOrNull()!=command || parts.size>2) return null
    return when(parts.getOrNull(1)) {
        null -> TrainCommand.OPEN
        "today" -> TrainCommand.TODAY
        "tomorrow" -> TrainCommand.TOMORROW
        "next" -> TrainCommand.NEXT
        "back" -> TrainCommand.BACK
        "update" -> TrainCommand.UPDATE
        else -> null
    }
}

internal fun trainSearchText(text:String)=text.lowercase(Locale.ROOT).replace('ё','е').filterNot { it in trainSearchSeparators }

internal enum class TrainUrgency { SOON, APPROACHING, LATER }

internal fun trainUrgency(seconds:Long)=when {
    seconds<=5*60 -> TrainUrgency.SOON
    seconds<20*60 -> TrainUrgency.APPROACHING
    else -> TrainUrgency.LATER
}
internal fun trainTime(value:String?)=value?.let {
    runCatching { OffsetDateTime.parse(it).format(DateTimeFormatter.ofPattern("HH:mm",Locale.ROOT)) }.getOrNull()
}
internal fun trainMinutes(departure:String?,arrival:String?):Long?=runCatching {
    Duration.between(OffsetDateTime.parse(departure),OffsetDateTime.parse(arrival)).toMinutes().takeIf { it>=0 }
}.getOrNull()
