package app.submarine

import app.submarine.net.WeatherApi
import app.submarine.net.WeatherCity
import app.submarine.net.parseDiskWeather
import app.submarine.net.parseDiskWeatherCities
import java.time.Instant
import java.time.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class WeatherMacroTest {
    @Test fun geocodingKeepsCityContextAndForecastUsesLocalTime() {
        val api=WeatherApi { url,params ->
            val response=if(url.endsWith("/search")) {
                assertEquals("Воронеж",params["name"])
                assertEquals("ru",params["language"])
                """{"results":[{"id":1,"name":"Воронеж","latitude":51.67,"longitude":39.18,
                   "admin1":"Воронежская область","country":"Россия"}, {"id":2,"name":"Воронеж","latitude":91}]}"""
            } else {
                assertEquals("7",params["forecast_days"])
                assertEquals("auto",params["timezone"])
                """{"timezone":"Europe/Moscow","current":{"time":"2026-12-11T11:15","temperature_2m":0,"is_day":1},
                "hourly":{"time":["2026-12-11T11:00","2026-12-11T12:00"],"temperature_2m":[-1,null],
                "weather_code":[3,71],"is_day":[0,1]},"daily":{"time":["2026-12-11"],
                "temperature_2m_max":[0],"temperature_2m_min":[-3],"precipitation_probability_max":[10]}}"""
            }
            Json.parseToJsonElement(response).jsonObject
        }
        val city=api.cities("Воронеж","ru").single()
        assertEquals("Воронежская область · Россия",city.place)
        val forecast=api.forecast(city)
        assertEquals("Europe/Moscow",forecast.timezone)
        assertEquals(11,forecast.current?.time?.hour)
        assertFalse(forecast.hours.first().daylight)
        assertNull(forecast.hours.last().temperature)
        assertEquals(10,forecast.days.single().chance)
    }

    @Test fun monthCombinesModelMembersAndKeepsMissingDatesMissing() {
        val api=WeatherApi { url,params ->
            assertTrue(url.endsWith("/seasonal"))
            assertEquals("ecmwf_ec46",params["models"])
            assertEquals("30",params["forecast_days"])
            Json.parseToJsonElement("""{"daily":{"time":["2026-12-11","2026-12-12"],
                "temperature_2m_max":[2,null],"temperature_2m_max_member01":[4,null],
                "temperature_2m_min":[-5,null],"temperature_2m_min_member01":[-3,null],
                "precipitation_sum":[1,null],"precipitation_sum_member01":[3,null]}}""").jsonObject
        }
        val result=api.month(WeatherCity(1,"Воронеж","","",51.67,39.18)).single()
        assertEquals(LocalDate.parse("2026-12-11"),result.date)
        assertEquals(3.0,result.high)
        assertEquals(-4.0,result.low)
        assertEquals(2.0,result.rain)
        assertNull(result.chance)
    }

    @Test fun diskBackupKeepsItsTimestampAndRejectsWrongCityAndExpiredForecast() {
        val now=Instant.parse("2026-12-11T09:00:00Z")
        val time=now.minusSeconds(600)
        val city=WeatherCity(472045,"Воронеж","","",51.67,39.18)
        val payload="""{"version":1,"cityId":472045,"updatedAt":${time.epochSecond},"monthUpdatedAt":${time.epochSecond},
            "forecast":{"timezone":"Europe/Moscow","hourly":{"time":["2026-12-11T12:00"],"temperature_2m":[-1]},
            "daily":{"time":["2026-12-11"],"temperature_2m_max":[0],"temperature_2m_min":[-3]}},
            "month":{"daily":{"time":["2026-12-21"],"temperature_2m_max":[1],"temperature_2m_min":[-4]}}}""".encodeToByteArray()
        val saved=parseDiskWeather(payload,city,now)
        assertEquals(time,saved.updatedAt)
        assertEquals(-1.0,saved.forecast.hours.single().temperature)
        assertEquals(-4.0,saved.month.single().low)
        assertThrows(IllegalArgumentException::class.java) { parseDiskWeather(payload,city.copy(id=2),now) }
        assertThrows(java.io.IOException::class.java) { parseDiskWeather(payload,city,now.plusSeconds(86_400)) }
    }

    @Test fun diskSearchFindsOnlyCitiesFromItsCatalog() {
        val payload="""{"version":1,"cities":[{"id":472045,"name":"Воронеж","region":"Воронежская область",
            "country":"Россия","latitude":51.67,"longitude":39.18}]}""".encodeToByteArray()
        assertEquals(472045L,parseDiskWeatherCities(payload,"ворон").single().id)
        assertTrue(parseDiskWeatherCities(payload,"Москва").isEmpty())
    }
}
