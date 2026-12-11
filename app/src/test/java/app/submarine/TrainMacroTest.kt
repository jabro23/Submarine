package app.submarine

import app.submarine.core.*
import app.submarine.net.*
import java.io.InputStream
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class TrainMacroTest {
    private val date=LocalDate.parse("2026-12-10")
    private val key="fixture-key"

    @Test fun startupScheduleRetriesATransientFailureBeforeShowingAnError() = runBlocking {
        var attempts=0
        var waits=0
        val result=fetchTrainSchedule(retryTransient=true,waitBeforeRetry={waits++}) {
            if(++attempts==1) throw IOException()
            "updated schedule"
        }
        assertEquals("updated schedule",result)
        assertEquals(2,attempts)
        assertEquals(1,waits)
    }

    @Test fun retryDoesNotIgnoreRateLimitsOrLoopOnRepeatedFailure() = runBlocking {
        for(code in listOf(401,429,503)) {
            var attempts=0
            val error=runCatching {
                fetchTrainSchedule(retryTransient=true,waitBeforeRetry={}) {
                    attempts++
                    throw TrainHttpError(code)
                }
            }.exceptionOrNull() as TrainHttpError
            assertEquals(code,error.code)
            assertEquals(if(code==503) 2 else 1,attempts)
        }
    }

    @Test fun onlyExactEnabledCommandsOpenLocally() {
        assertNull(TrainMacroOptions().match("/train"))
        val options=TrainMacroOptions(enabled=true,command="/electric")
        assertEquals(TrainCommand.OPEN,options.match("/electric"))
        assertEquals(TrainCommand.TOMORROW,options.match("/electric tomorrow"))
        assertEquals(TrainCommand.BACK,options.match("/electric back"))
        assertNull(options.match("/train"))
        assertNull(options.match("/electric today please"))
        assertNull(options.copy(enabled=false).match("/electric"))
        assertEquals("елки",trainSearchText(" Ёлки "))
    }

    @Test fun whiteScheduleBackgroundIsOptInAndSurvivesExport() {
        assertFalse(codec.decodeFromString<TrainMacroOptions>("{}").whiteScheduleBackground)
        val saved=TrainMacroOptions(whiteScheduleBackground=true)
        val exported=kotlinx.serialization.json.Json.encodeToString(TrainMacroOptions.serializer(),saved)
        assertTrue(kotlinx.serialization.json.Json.decodeFromString<TrainMacroOptions>(exported).whiteScheduleBackground)
    }

    @Test fun reminderIgnoresElapsedThresholdsAndProcessesEveryDueWarningOnce() {
        val departure=9_000_000L
        val settings=TrainReminderSettings(setOf(5,10,20,40),sound=false,vibration=true)
        val train=TrackedTrain("test","profile","Train","Route",departure,settings).applySettings(settings,departure-18*60_000L)
        assertEquals(setOf(20,40),train.handled)
        assertEquals(departure-10*60_000L,train.nextEvent())
        assertTrue(train.due(departure-11*60_000L).isEmpty())
        assertEquals(setOf(5,10),train.due(departure-4*60_000L))
        val afterAlert=train.copy(handled=train.handled+train.due(departure-4*60_000L))
        assertEquals(departure,afterAlert.nextEvent())
        assertTrue(afterAlert.due(departure-3*60_000L).isEmpty())
        assertFalse(TrainMacroOptions(reminders=settings.copy(minutes=setOf(3))).valid())
    }

    @Test fun countdownSelectsTheNextThreeAndSkipsMissingOrDepartedTimes() {
        val rows=mock { _,_-> """{"schedule":[
            {"departure":"2026-12-10T18:25:00+03:00","thread":{"number":"4"}},
            {"departure":"2026-12-10T18:10:00+03:00","thread":{"number":"2"}},
            {"arrival":"2026-12-10T18:03:00+03:00"},
            {"departure":"2026-12-10T17:55:00+03:00","thread":{"number":"0"}},
            {"departure":"2026-12-10T18:20:00+03:00","thread":{"number":"3"}},
            {"departure":"2026-12-10T18:05:00+03:00","thread":{"number":"1"}}
        ]}""" }.schedule(key,TrainQuery("s100",null,date)).rows
        val now=java.time.Instant.parse("2026-12-10T15:00:00Z").toEpochMilli()
        assertEquals(listOf("1","2","3"),rows.nextTrainTrips(now).map { it.number })
        assertEquals(listOf("2","3","4"),rows.nextTrainTrips(now+6*60_000).map { it.number })
    }

    @Test fun stationSeparatorsAndDepartureThresholdsAreConsistent() {
        val names=listOf("Воронеж 1", "Воронеж-1", "Воронеж–1", "ВОРОНЕЖ 1", "Воронеж1")
        assertEquals(setOf("воронеж1"),names.map(::trainSearchText).toSet())
        assertEquals(TrainUrgency.LATER,trainUrgency(20*60L))
        assertEquals(TrainUrgency.APPROACHING,trainUrgency(20*60L-1))
        assertEquals(TrainUrgency.APPROACHING,trainUrgency(10*60L))
        assertEquals(TrainUrgency.APPROACHING,trainUrgency(5*60L+1))
        assertEquals(TrainUrgency.SOON,trainUrgency(5*60L))
    }

    @Test fun routesUseDocumentedParametersAndPreserveUnclassifiedPlatformText() {
        val fixture=mock { method,args ->
            assertEquals("search",method)
            assertEquals("suburban",args["transport_types"])
            assertEquals("true",args["transfers"])
            assertEquals("s100",args["from"])
            assertEquals("s200",args["to"])
            assertEquals("100",args["offset"])
            """{"pagination":{"total":101},"segments":[{"departure":"2026-12-10T23:40:00+03:00",
             "arrival":"2026-12-11T01:15:00+04:00","departure_platform":"3 путь","arrival_platform":null,
             "thread":{"uid":"service","number":"6402","title":"Маршрут","carrier":{"title":"Перевозчик"}}}]}"""
        }
        val page=fixture.schedule(key,TrainQuery("s100","s200",date,true),100)
        assertEquals(101,page.total)
        val trip=page.rows.single()
        assertEquals(35L,trip.duration)
        assertEquals("01:15",trip.arrivalLabel)
        assertEquals("3 путь",trip.departurePlatform)
        assertNull(trip.arrivalPlatform)
        assertEquals("Перевозчик",trip.carrier)
    }

    @Test fun stationScheduleEmptyResponseIsValidAndRouteUsesThreadId() {
        val fixture=mock { method,args ->
            when(method) {
                "schedule" -> {
                    assertEquals("s100",args["station"])
                    assertEquals("departure",args["event"])
                    """{"schedule":[]}"""
                }
                "thread" -> {
                    assertEquals("service",args["uid"])
                    """{"stops":[{"station":{"code":"s100","title":"Станция"},"platform":"3 путь","stop_time":20}]}"""
                }
                else -> error(method)
            }
        }
        assertTrue(fixture.schedule(key,TrainQuery("s100",null,date)).rows.isEmpty())
        assertEquals("3 путь",fixture.thread(key,"service",date).single().platform)
    }

    @Test fun errorsAndMalformedResponsesCannotBecomeAnEmptyTimetable() {
        listOf(401,403,429,503).forEach { code ->
            val error=assertThrows(TrainHttpError::class.java) {
                mock { _,_->throw TrainHttpError(code,1234) }.schedule(key,TrainQuery("s100",null,date))
            }
            assertEquals(code,error.code)
        }
        assertThrows(java.io.IOException::class.java) {
            mock { _,_->"{}" }.schedule(key,TrainQuery("s100",null,date))
        }
    }

    private fun mock(response:(String,Map<String,String>)->String)=TrainApi(object:TrainHttp {
        override fun <T> read(method:String,parameters:Map<String,String>,key:String,parse:(InputStream)->T):T {
            assertEquals(this@TrainMacroTest.key,key)
            return response(method,parameters).byteInputStream().use(parse)
        }
    })
}
