package app.submarine.data

import android.content.Context
import android.util.AtomicFile
import app.submarine.net.DiskWeatherForecast
import app.submarine.net.WeatherCity
import app.submarine.net.WeatherApi
import app.submarine.net.parseDiskWeather
import java.io.File
import java.time.Instant
import kotlinx.serialization.json.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

internal class WeatherLocalCache(context:Context) {
    private companion object { val ioLock=Any() }
    private val directory=File(context.cacheDir,"weather-forecast")

    internal data class Entry(val forecast:DiskWeatherForecast,val fromDisk:Boolean)
    internal data class Refresh(val entry:Entry?,val failed:Boolean)

    suspend fun refresh(city:WeatherCity,api:WeatherApi,backup:suspend ()->ByteArray):Refresh {
        return try {
            Refresh(runInterruptible(Dispatchers.IO) { saveForecast(city,api.forecastDocument(city),Instant.now()) },false)
        } catch(e:CancellationException) { throw e }
        catch(_:Exception) {
            try {
                val bytes=backup()
                Refresh(runInterruptible(Dispatchers.IO) { saveDisk(city,bytes) },false)
            } catch(e:CancellationException) { throw e }
            catch(_:Exception) { Refresh(runInterruptible(Dispatchers.IO) { read(city) },true) }
        }
    }

    fun read(city:WeatherCity):Entry? = synchronized(ioLock) {
        document(city)?.let { data ->
            runCatching { Entry(parseDiskWeather(data,city),data["fromDisk"]?.jsonPrimitive?.booleanOrNull==true) }.getOrNull()
        }
    }

    fun saveForecast(city:WeatherCity,forecast:JsonObject,updatedAt:Instant):Entry = synchronized(ioLock) {
        val newer=buildJsonObject {
            put("version",1)
            put("cityId",city.id)
            put("updatedAt",updatedAt.epochSecond)
            put("forecast",forecast)
            document(city)?.let { previous ->
                previous["month"]?.let { put("month",it) }
                previous["monthUpdatedAt"]?.let { put("monthUpdatedAt",it) }
            }
        }
        val parsed=parseDiskWeather(newer,city)
        save(city,newer)
        Entry(parsed,false)
    }

    fun saveDisk(city:WeatherCity,bytes:ByteArray):Entry = synchronized(ioLock) {
        val data=Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        val parsed=parseDiskWeather(data,city)
        val previous=read(city)
        if(previous!=null && parsed.updatedAt.isBefore(previous.forecast.updatedAt)) return@synchronized previous
        save(city,JsonObject(data+("fromDisk" to JsonPrimitive(true))))
        Entry(parsed,true)
    }

    fun saveMonth(city:WeatherCity,month:JsonObject) = synchronized(ioLock) {
        val previous=document(city) ?: return@synchronized
        save(city,JsonObject(previous+mapOf("month" to month,"monthUpdatedAt" to JsonPrimitive(Instant.now().epochSecond))))
    }

    private fun file(city:WeatherCity)=AtomicFile(File(directory,"${city.id}.json"))
    private fun document(city:WeatherCity):JsonObject?=runCatching {
        file(city).openRead().use {
            if(it.channel.size()>256*1024) return null
            Json.parseToJsonElement(it.readBytes().decodeToString()).jsonObject
        }
    }.getOrNull()

    private fun save(city:WeatherCity,document:JsonObject) {
        runCatching {
            directory.mkdirs()
            val stored=file(city)
            val output=stored.startWrite()
            try {
                output.write(document.toString().encodeToByteArray())
                stored.finishWrite(output)
            } catch(e:Exception) { stored.failWrite(output); throw e }
        }
    }
}
