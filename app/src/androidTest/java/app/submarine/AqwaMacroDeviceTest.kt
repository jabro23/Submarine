package app.submarine

import android.content.ContextWrapper
import android.net.Uri
import android.os.Bundle
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.MacroFailure
import app.submarine.core.localMacroValues
import app.submarine.core.snapshotMessage
import app.submarine.data.Repository
import app.submarine.net.DiskApi
import app.submarine.net.YandexAccount
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

class AqwaMacroDeviceTest {
    @Test fun importsTheEntireAqwaKitInOneProfile() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        val assets = instrumentation.context.assets
        val root = Files.createTempDirectory(target.cacheDir.toPath(), "aqwa-kit-").toFile()
        val context = object : ContextWrapper(target) { override fun getFilesDir() = root }
        try {
            val repo = Repository(context).also { it.load() }
            val commands = setOf("/ping", "/rad", "/rh", "/temp", "/wind", "/w", "/wh", "/wd", "/radtime", "/wtime", "/updated")
            val macroFiles = assets.list("aqwa/macros").orEmpty().filter { it.endsWith(".json") }
            val examples = assets.list("aqwa/examples").orEmpty().filter { it.endsWith(".json") }
            assertEquals(11, macroFiles.size)
            assertEquals(listOf("variable-only.json"), examples)
            val keys = mutableListOf<String>()
            for (asset in macroFiles.map { "aqwa/macros/$it" } + examples.map { "aqwa/examples/$it" }) {
                val file = File(root, asset.substringAfterLast('/'))
                assets.open(asset).use { input -> file.outputStream().use { input.copyTo(it) } }
                keys.add(repo.importChatMacro(Uri.fromFile(file)))
            }
            val definitions = repo.state.value.chatMacros.map { it.definition }
            assertEquals(12, definitions.size)
            assertEquals(12, keys.toSet().size)
            assertEquals(commands, definitions.map { it.command }.filter { it.isNotEmpty() }.toSet())
            val variables = definitions.mapNotNull { it.variable }
            assertEquals(10, variables.size)
            assertEquals(variables.size, variables.toSet().size)
            for (definition in definitions) {
                val source = definition.source ?: continue
                val interval = when (source.file) {
                    "radiation.json" -> 300
                    "weather.json" -> 600
                    else -> error("Unexpected Aqwa source")
                }
                assertEquals(definition.name, interval, source.refreshSeconds)
            }
            assertNull(definitions.single { it.command == "/ping" }.source)
            assertNull(definitions.single { it.command == "/updated" }.source)
        } finally {
            check(root.canonicalFile.parentFile == target.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun sourceValuesSurviveRestartAndPartialFailure() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val root = Files.createTempDirectory(target.cacheDir.toPath(), "aqwa-").toFile()
        val context = object : ContextWrapper(target) { override fun getFilesDir() = root }
        try {
            val repo = Repository(context).also { it.load() }
            val definition = File(root, "macro.json").apply {
                writeText("""{"name":"Weather","variable":"aqwa_time","source":{"file":"weather.json","field":"updated"}}""")
            }
            val key = repo.importChatMacro(Uri.fromFile(definition))
            assertFalse(repo.state.value.chatMacros.single().enabled)
            repo.enableChatMacro(key, true)
            definition.writeText("""{"name":"Temperature","variable":"aqwa_temp","source":{"file":"weather.json","field":"temperature"}}""")
            repo.enableChatMacro(repo.importChatMacro(Uri.fromFile(definition)), true)
            val lastGood = "05.12.2026 21:00 ☔\nПрогноз обновлён"
            val now = System.currentTimeMillis()
            val fields = setOf("updated", "temperature")
            repo.updateMacroFile("weather.json", fields, mapOf("updated" to lastGood, "temperature" to "-3.2"), now)
            repo.updateMacroFile("weather.json", fields, mapOf("temperature" to "-4"), now + 5)
            repo.autoMacroUnits(true)

            val reopened = Repository(context).also { it.load() }.state.value
            val restored = requireNotNull(reopened.localMacroValues()["aqwa_time"])
            assertEquals(lastGood, restored.value)
            assertEquals(now, restored.updatedAt)
            assertEquals(now + 5, restored.checkedAt)
            assertTrue(restored.failed)
            assertTrue(reopened.autoMacroUnits)
            assertEquals("-4", reopened.macroSourceValues["weather.json/temperature"]?.value)
            assertEquals("Обновлено: $lastGood", reopened.snapshotMessage("Обновлено: {{aqwa_time}}"))
            assertEquals("-4 °C", reopened.snapshotMessage("{{aqwa_temp}}"))
        } finally {
            check(root.canonicalFile.parentFile == target.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
        Unit
    }

    @Test fun checkLiveAqwaWhenTestAccountIsSignedIn() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun report(message: String) {
            Log.i("SubmarineAqwa", message)
            instrumentation.sendStatus(2, Bundle().apply { putString("aqwa", message) })
        }
        val account = YandexAccount(instrumentation.targetContext)
        val signedIn = account.isSignedIn()
        if (!signedIn) report("Live check skipped: no signed-in test account")
        assumeTrue("No signed-in test account", signedIn)
        val api = DiskApi(account)
        val sources = mapOf(
            "radiation.json" to setOf("dose", "history_text", "timestamp", "updated"),
            "weather.json" to setOf("temperature", "wind", "text", "hourly_text", "daily_text", "timestamp", "updated")
        )
        val problems = sources.mapNotNull { (file, fields) ->
            try {
                val result = api.macroFields(file, fields)
                report("$file: downloaded, ${result.values.size}/${fields.size} fields parsed")
                result.errors.entries.takeIf { it.isNotEmpty() }?.joinToString { (field, problem) -> "$file/$field: $problem" }
            } catch (problem: MacroFailure) {
                "$file: ${problem.problem} (${problem.status})".also(::report)
            }
        }
        assertTrue(problems.joinToString(), problems.isEmpty())
    }
}
