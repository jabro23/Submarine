package app.submarine

import app.submarine.core.*
import app.submarine.net.DiskHttpException
import app.submarine.net.MacroRefreshSchedule
import app.submarine.net.loadAqwaDownloadLink
import app.submarine.net.macroDiskRequest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AqwaMacroTest {
    private fun fixture(path:String)=checkNotNull(javaClass.getResourceAsStream("/aqwa/$path")).use { it.readBytes() }

    @Test fun genericGuideExamplesShareOneSourceAndRenderBothKindsOfValues() {
        fun example(name:String)=checkNotNull(javaClass.getResourceAsStream("/macros/$name.json")).use { it.readBytes() }
        val macros=listOf("build_queue","build_service").map {
            InstalledChatMacro(parseMacroDefinition(example(it).decodeToString()),enabled=true)
        }
        assertEquals(listOf("/buildqueue",""),macros.map { it.definition.command })
        val sources=macros.map { checkNotNull(it.definition.source) }
        assertEquals(setOf("builds.json"),sources.map { it.file }.toSet())
        val values=parseMacroFields(example("builds"),sources.map { it.field }.toSet())
        assertTrue(values.errors.isEmpty())
        val state=VaultState(chatMacros=macros,macroSourceValues=sources.associate {
            it.cacheKey to macroSample(values.values.getValue(it.field),1_800_000_000_000L)
        })
        assertEquals("В очереди сборок · 3",state.renderMacroReply(macros.first()))
        assertEquals("Сборки принимаются · 3",state.snapshotMessage("{{build_service}} · {{build_queue}}"))
    }

    @Test fun optionalEmojiChangesNewSnapshotsAndStatusWithoutChangingSourceValues() {
        val now=1_800_000_000_000L
        val definition=parseMacroDefinition(fixture("macros/macro_radiation.json").decodeToString())
        val source=checkNotNull(definition.source)
        val saved=mapOf(source.cacheKey to macroSample("12.0",now))
        val macro=InstalledChatMacro(definition,true,number="12.0",publishedNumber="12.0")
        val state=VaultState(status="{{radiation}}",chatMacros=listOf(macro),macroSourceValues=saved)
        val decorated=state.copy(autoMacroEmoji=true)
        assertEquals("12.0",state.snapshotMessage(state.status))
        assertEquals("☢️ 12.0",decorated.snapshotMessage(state.status))
        assertEquals("Радиационный фон · ☢️ 12.0 мкР/ч",decorated.renderMacroReply(macro))
        assertEquals("☢️ 12.0",decorated.publishedStatus())
        assertEquals(saved,decorated.macroSourceValues)
        assertEquals("☢️ 12.0",definition.displayValue("☢️ 12.0",true))
        val custom=definition.copy(emoji="⚓").also(ChatMacro::validate)
        assertEquals("⚓ 12.0",custom.displayValue("12.0",true))
        assertEquals(MacroProblem.EMOJI,assertThrows(MacroFailure::class.java) {
            definition.copy(emoji="text").validate()
        }.problem)
    }

    @Test fun optionalUnitsFormatNumericValuesWithoutRepeatingTemplateSuffixes() {
        val now=1_800_000_000_000L
        val author=newId()
        val reader=newId()
        val peer=Peer(author,"Author","")
        val definitions=listOf("macro_radiation.json","macro_temperature.json","macro_wind.json","macro_weather.json")
            .map { parseMacroDefinition(fixture("macros/$it").decodeToString()) }
        val macros=definitions.map { InstalledChatMacro(it,true) }
        val raw=listOf("12.0","-3.2","4.7","🌡 −3.2 °C\nВетер: 4.7 м/с")
        val data=definitions.zip(raw).associate { (macro,value) -> checkNotNull(macro.source).cacheKey to macroSample(value,now) }
        val state=VaultState(status="{{radiation}} и {{temperature}} °C",macroProfileRevision=now,
            chatMacros=macros,macroSourceValues=data)
        val decorated=state.copy(autoMacroUnits=true)
        val template="{{radiation}}; {{temperature}}; {{wind}}"
        assertEquals("12.0; -3.2; 4.7",state.snapshotMessage(template))
        assertEquals("12.0 мкР/ч; -3.2 °C; 4.7 м/с",decorated.snapshotMessage(template))
        assertEquals("Радиационный фон · 12.0 мкР/ч",decorated.renderMacroReply(macros.first()))
        assertEquals("Температура · -3.2 °C",decorated.renderMacroReply(macros[1]))
        assertEquals("Ветер · 4.7 м/с",decorated.renderMacroReply(macros[2]))
        assertEquals(raw[3],decorated.renderMacroReply(macros[3]))
        assertEquals("☢️ 12.0 мкР/ч",decorated.copy(autoMacroEmoji=true).snapshotMessage("{{radiation}}"))
        val receiver=VaultState(peers=listOf(peer)).acceptMacroPublication(author,reader,
            checkNotNull(decorated.macroPublication(reader,author)),now)
        assertEquals("12.0 мкР/ч и -3.2 °C",receiver.peerMacroStatus(peer,now).text)
        val manual=macros[2].copy(definition=macros[2].definition.copy(unit="км/ч",reply="Ветер · {value}"))
        assertEquals("Ветер · 4.7 км/ч",decorated.renderMacroReply(manual))
        assertEquals(data,decorated.macroSourceValues)
    }

    @Test fun allElevenCommandsRenderTheRouterSchema() {
        val commands=mapOf(
            "/ping" to "macro_ping.json", "/rad" to "macro_radiation.json", "/rh" to "macro_rad_history.json",
            "/temp" to "macro_temperature.json", "/wind" to "macro_wind.json", "/w" to "macro_weather.json",
            "/wh" to "macro_forecast_hourly.json", "/wd" to "macro_forecast_daily.json", "/radtime" to "radtime.json",
            "/wtime" to "wtime.json", "/updated" to "updated.json"
        )
        val macros=commands.map { (command,file) ->
            val macro=parseMacroDefinition(fixture("macros/$file").decodeToString())
            assertEquals(command,macro.command)
            InstalledChatMacro(macro,enabled=true)
        }
        val sources=macros.mapNotNull { it.definition.source }.groupBy { it.file }
        val now=1_800_000_000_000L
        val values=sources.flatMap { (file,fields) ->
            val parsed=parseMacroFields(fixture(file),fields.mapTo(linkedSetOf()) { it.field })
            assertTrue(parsed.errors.isEmpty())
            fields.map { it.cacheKey to macroSample(parsed.values.getValue(it.field),now) }
        }.toMap()
        val state=VaultState(chatMacros=macros,macroSourceValues=values)
        val expected=mapOf(
            "/ping" to "На связи", "/rad" to "Радиационный фон · 12.0 мкР/ч",
            "/rh" to "05.12 20:38 МСК · 13.0 мкР/ч\n05.12 20:48 МСК · 12.0 мкР/ч",
            "/temp" to "Температура · -3.2 °C", "/wind" to "Ветер · 4.7 м/с",
            "/w" to "🌡 −3.2 °C, облачно\nВетер: 4.7 м/с",
            "/wh" to "05.12 21:00 · −3.4 °C\n05.12 22:00 · −4.0 °C\nДанные: 05.12 20:45 МСК",
            "/wd" to "06.12 · −7/−2 °C\n07.12 · −6/−1 °C\nДанные: 05.12 20:45 МСК",
            "/radtime" to "Радиация · 05.12.2026 20:51:50 МСК",
            "/wtime" to "Погода · 05.12.2026 20:52:11 МСК",
            "/updated" to "Радиация · 05.12.2026 20:51:50 МСК\nПогода · 05.12.2026 20:52:11 МСК"
        )
        for((command,reply) in expected) {
            val matched=checkNotNull(matchingMacro(state,command,false,now,now))
            assertEquals(command,reply,state.renderMacroReply(matched))
        }
        val combined=macros.first { it.definition.command=="/updated" }
        assertNull(combined.definition.source)
        assertEquals(setOf("radiation.json","weather.json"),state.macroSourcesFor(combined).map { it.file }.toSet())
        assertEquals("12.0 / 🌡 −3.2 °C, облачно\nВетер: 4.7 м/с",state.snapshotMessage("{{radiation}} / {{weather}}"))
    }

    @Test fun acceptsPrimitivesAndExplainsMalformedOrMissingFields() {
        val json="""{"count":3,"decimal":-2.75,"numericText":"0004.0","multi":"☢️ время\n12:00","date":"05.12.2026","flag":true,"empty":"  ","null":null,"list":[],"object":{}}"""
        val parsed=parseMacroFields(json.encodeToByteArray(),setOf("count","decimal","numericText","multi","date","flag","empty","null","list","object","absent"))
        assertEquals(mapOf("count" to "3","decimal" to "-2.75","numericText" to "0004.0","multi" to "☢️ время\n12:00",
            "date" to "05.12.2026","flag" to "true"),parsed.values)
        assertEquals(MacroProblem.EMPTY_VALUE,parsed.errors["empty"])
        assertEquals(MacroProblem.EMPTY_VALUE,parsed.errors["null"])
        assertEquals(MacroProblem.MISSING_FIELD,parsed.errors["absent"])
        assertEquals(MacroProblem.UNSUPPORTED_VALUE,parsed.errors["list"])
        assertEquals(MacroProblem.UNSUPPORTED_VALUE,parsed.errors["object"])
        assertEquals(MacroProblem.INVALID_JSON,assertThrows(MacroFailure::class.java) {
            parseMacroFields("{".encodeToByteArray(),setOf("x"))
        }.problem)
    }

    @Test fun refreshIntervalAndSourceValidationHaveDistinctReasons() {
        for(interval in listOf(0,300,900,86400)) ChatMacroSource("radiation.json","dose",interval).validate()
        val initial=ChatMacroSource("radiation.json","dose",60)
        assertEquals(MacroProblem.REFRESH_INTERVAL,assertThrows(MacroFailure::class.java){initial.validate()}.problem)
        assertEquals(MacroProblem.SOURCE_FILE,assertThrows(MacroFailure::class.java){initial.copy(file="../private.json").validate()}.problem)
        assertEquals(MacroProblem.SOURCE_FIELD,assertThrows(MacroFailure::class.java){initial.copy(field="bad.field").validate()}.problem)
        parseMacroDefinition("""{"name":"Time","variable":"time","source":{"file":"weather.json","field":"updated"}}""")
    }

    @Test fun probesAppRootFirstAndDoesNotMaskAccessDenied() = runBlocking {
        val requested=mutableListOf<String>()
        assertEquals("opaque",loadAqwaDownloadLink("weather.json") { path ->
            requested+=path
            if(requested.size==1) throw DiskHttpException(404,"fixture")
            "opaque"
        })
        assertEquals(listOf("app:/weather.json","app:/Aqwa/weather.json"),requested)
        requested.clear()
        val failure=try {
            macroDiskRequest("link") {
                loadAqwaDownloadLink("weather.json") { path ->
                    requested+=path
                    throw DiskHttpException(403,"fixture")
                }
            }
        } catch(e:MacroFailure){ e }
        assertEquals(403,failure.status)
        assertEquals(MacroProblem.ACCESS_DENIED,failure.problem)
        assertEquals(listOf("app:/weather.json"),requested)
        val statuses=mapOf(
            401 to MacroProblem.AUTHORIZATION, 404 to MacroProblem.FILE_NOT_FOUND,
            429 to MacroProblem.RATE_LIMIT, 503 to MacroProblem.SERVER
        )
        for((status,expected) in statuses) {
            val classified=runCatching { macroDiskRequest("download") { throw DiskHttpException(status,"fixture") } }
                .exceptionOrNull() as MacroFailure
            assertEquals(expected,classified.problem)
            assertEquals(status,classified.status)
        }
        val offline=runCatching { macroDiskRequest("link") { throw java.io.IOException() } }.exceptionOrNull() as MacroFailure
        assertEquals(MacroProblem.NETWORK,offline.problem)
    }

    @Test fun schedulerUsesPersistedChecksRetriesEarlyAndNoticesNewFields() {
        val source=ChatMacroSource("weather.json","updated",900)
        val now=1_800_000_000_000L
        val schedule=MacroRefreshSchedule()
        val samples=mapOf(source.cacheKey to macroSample("05.12.2026",now))
        assertFalse(schedule.due(source.file,listOf(source),samples,now+1_000,20))
        assertTrue(schedule.due(source.file,listOf(source),samples,now+900_001,40))
        schedule.record(source.file,setOf("updated"),100,true)
        assertFalse(schedule.due(source.file,listOf(source),samples,now+900_100,110))
        assertTrue(schedule.due(source.file,listOf(source),samples,now+960_100,60_100))
        assertTrue(schedule.due(source.file,listOf(source,source.copy(field="text")),samples,now,110))
        assertFalse(schedule.due(source.file,listOf(source.copy(refreshSeconds=0)),emptyMap(),now,110))
    }

    @Test fun textSurvivesStatusPublicationAndIsNotReinterpretedAsATemplate() {
        val time=1_800_000_000_000L
        val author=newId()
        val reader=newId()
        val peer=Peer(author,"Author","")
        val source=ChatMacroSource("weather.json","text")
        val macro=InstalledChatMacro(ChatMacro("Weather","/w","{{weather}}",source=source,variable="weather"),true)
        val multiline="Прогноз ☔\n{{other}}"
        val state=VaultState(status="{{weather}}",macroProfileRevision=time,chatMacros=listOf(macro),
            macroSourceValues=mapOf(source.cacheKey to macroSample(multiline,time)))
        val receiver=VaultState(peers=listOf(peer)).acceptMacroPublication(author,reader,
            checkNotNull(state.macroPublication(reader,author)),time)
        assertEquals(multiline,state.renderMacroReply(macro))
        assertEquals(multiline,receiver.peerMacroStatus(peer,time).text)
        val commandValue=state.copy(macroSourceValues=mapOf(source.cacheKey to macroSample("/ping",time)))
        assertNull(commandValue.renderMacroReply(macro))
        assertEquals("/ping",commandValue.snapshotMessage("{{weather}}"))
    }
}
