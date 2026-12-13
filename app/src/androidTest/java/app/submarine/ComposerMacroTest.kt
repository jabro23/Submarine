package app.submarine

import android.content.ContextWrapper
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.data.Repository
import app.submarine.core.parseMacroDefinition
import app.submarine.core.ChatMacro
import app.submarine.ui.MacroExamplesMenu
import app.submarine.ui.MacroVariablePicker
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ComposerMacroTest {
    private fun find(node:AccessibilityNodeInfo?,label:String):AccessibilityNodeInfo? {
        if(node==null || node.text?.toString()==label || node.contentDescription?.toString()==label) return node
        for(index in 0 until node.childCount) find(node.getChild(index),label)?.let { return it }
        return null
    }

    private fun node(label:String):AccessibilityNodeInfo? {
        val ins=InstrumentationRegistry.getInstrumentation()
        return (1..30).firstNotNullOfOrNull {
            SystemClock.sleep(60)
            if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
            find(ins.uiAutomation.rootInActiveWindow,label)
        }
    }

    private fun click(label:String) {
        var target=checkNotNull(node(label),{label})
        while(!target.isClickable) target=checkNotNull(target.parent)
        assertTrue(target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    @Test fun examplesAreHiddenBehindOneButtonAndCopyTheirOwnTemplates() {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val selection=java.util.concurrent.atomic.AtomicReference("")
        val examples=listOf(
            R.string.macro_template,R.string.macro_data_example,R.string.macro_weather_example,
            R.string.macro_time_example,R.string.macro_combined_example
        ).map(app::getString)
        val button=app.getString(R.string.macro_examples)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme { MacroExamplesMenu(selection::set) } } }
            assertNotNull(node(button))
            assertNull(node(examples.first()))
            val chosen=examples.map { label ->
                click(button)
                click(label)
                SystemClock.sleep(350)
                parseMacroDefinition(selection.get())
            }
            assertEquals(5,chosen.distinct().size)
            assertEquals("dose",chosen[1].source?.field)
            assertEquals("hourly_text",chosen[2].source?.field)
            assertNull(node(examples.last()))
        }
    }

    @Test fun longMacroMenuScrollsToTheLastCommand() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext
        val commands=(1..20).map { ChatMacro("Macro $it","/macro$it","OK") }
        val chosen=java.util.concurrent.atomic.AtomicReference("")
        val action=AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD
        fun scrollable(node:AccessibilityNodeInfo?):AccessibilityNodeInfo? {
            if(node==null || action in node.actionList) return node
            for(index in 0 until node.childCount) scrollable(node.getChild(index))?.let { return it }
            return null
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                MacroVariablePicker(null,commands=commands,insert=chosen::set)
            } } }
            click(app.getString(R.string.macro_insert_command_or_variable))
            assertNotNull(node("/macro1 · Macro 1"))
            repeat(8) {
                if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                scrollable(ins.uiAutomation.rootInActiveWindow)?.performAction(action.id)
                SystemClock.sleep(280)
            }
            click("/macro20 · Macro 20")
            assertEquals("/macro20",chosen.get())
        }
    }

    @Test fun commandsFollowTheComposerLayoutAndVisibilitySetting() = runBlocking<Unit> {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"composer-macro-").toFile()
        val context=object:ContextWrapper(app){override fun getFilesDir()=root}
        val draft=mutableStateOf("")
        val group=mutableStateOf(false)
        val attachmentInside=mutableStateOf(false)
        val macroLabel="Вставить команду или переменную макроса"
        val attachLabel="Прикрепить фото, GIF или файл"
        val emojiLabel=app.getString(R.string.ui_choose_an_emoji)
        fun bounds(label:String)=Rect().also(checkNotNull(node(label),{label})::getBoundsInScreen)
        try {
            val repo=Repository(context).also { it.load() }
            repo.showComposerServiceCommands(true)
            for((command,direct) in listOf("private" to true,"group" to false)) {
                val json=root.resolve("$command.json")
                json.writeText("""{"name":"$command","command":"/$command","reply":"OK","direct":$direct,"groups":${!direct}}""")
                repo.importChatMacro(Uri.fromFile(json))
                repo.enableChatMacro("/$command",true)
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                    MessageComposer(if(group.value) "group-fixture" else "direct-fixture",draft.value,{draft.value=it},false,"",emptyList(),false,{},{},{},
                        repo=repo,groupMacros=group.value,attachmentInside=attachmentInside.value)
                } } }
                assertTrue(bounds(macroLabel).centerX()>bounds(attachLabel).centerX())
                scenario.onActivity { draft.value="Первая\nВторая" }
                SystemClock.sleep(500)
                assertTrue(bounds(macroLabel).centerX()>bounds(emojiLabel).centerX())
                scenario.onActivity { draft.value+="\nТретья" }
                SystemClock.sleep(650)
                val attachment=bounds(attachLabel)
                val macro=bounds(macroLabel)
                assertTrue(macro.centerY()>attachment.centerY())
                assertTrue(kotlin.math.abs(macro.centerX()-attachment.centerX())<5)
                scenario.onActivity { draft.value="" }
                click(macroLabel)
                click("/private · private")
                assertEquals("/private",draft.value)
                scenario.onActivity { draft.value=""; group.value=true }
                click(macroLabel)
                click("/group · group")
                assertEquals("/group",draft.value)
                scenario.onActivity { attachmentInside.value=true; draft.value="Первая" }
                SystemClock.sleep(500)
                assertTrue(bounds(macroLabel).centerX()>bounds(emojiLabel).centerX())
                scenario.onActivity { draft.value="Первая\nВторая" }
                SystemClock.sleep(500)
                assertTrue(bounds(macroLabel).centerY()>bounds(emojiLabel).centerY())
                assertTrue(kotlin.math.abs(bounds(macroLabel).centerX()-bounds(emojiLabel).centerX())<5)
                scenario.onActivity { draft.value="" }
                SystemClock.sleep(500)
                assertTrue(bounds(macroLabel).centerX()>bounds(emojiLabel).centerX())
                repo.showMacroCommandInComposer("/group",false)
                assertNull(node(macroLabel))
                assertTrue(repo.state.value.chatMacros.single { it.key=="/group" }.enabled)
                scenario.onActivity { group.value=false }
                assertNotNull(node(macroLabel))
                repo.showComposerMacros(false)
                assertNull(node(macroLabel))
            }
        } finally {
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
        }
    }
}
