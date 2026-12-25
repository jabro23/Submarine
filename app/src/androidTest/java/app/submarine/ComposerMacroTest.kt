package app.submarine

import android.content.ContextWrapper
import android.graphics.Rect
import android.net.Uri
import android.os.SystemClock
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.data.Repository
import app.submarine.core.parseMacroDefinition
import app.submarine.core.ChatMacro
import app.submarine.ui.MacroExamplesMenu
import app.submarine.ui.MacroVariablePicker
import app.submarine.ui.MacroSettings
import app.submarine.ui.PixelPet
import app.submarine.ui.PixelPetMacro
import app.submarine.core.PetKind
import app.submarine.ui.PixelPetOverlay
import app.submarine.ui.ConversationPets
import app.submarine.ui.dancerTarget
import app.submarine.ui.DancerScene
import app.submarine.ui.LocalDancerScene
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.dp
import app.submarine.ui.observePixelPetTaps
import app.submarine.ui.rememberPixelPetTaps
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

    @Test fun petMacroSwitchSavesThePreference() = runBlocking<Unit> {
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"pet-settings-").toFile()
        val context=object:ContextWrapper(app){override fun getFilesDir()=root}
        val label=app.getString(R.string.macro_cat)
        try {
            val repo=Repository(context).also { it.load() }
            assertFalse(repo.state.value.petMacrosEnabled)
            assertFalse(repo.state.value.showComposerMacros)
            assertFalse(repo.state.value.showComposerServiceCommands)
            val cat=PetKind.CAT
            val dancer=PetKind.DANCER
            repo.enablePetKind(cat,true)
            repo.enablePetKind(dancer,true)
            repo.togglePet(cat,PixelPet.CAT.name)
            repo.togglePet(dancer,PixelPet.MIO.name)
            val restored=Repository(context).also { it.load() }
            assertEquals(mapOf(cat to PixelPet.CAT.name,dancer to PixelPet.MIO.name),restored.state.value.activePets)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme { MacroSettings(repo) } } }
                click(label)
                assertTrue("The switch disables the pet macros",(1..25).any {
                    if(cat !in repo.state.value.enabledPetKinds.orEmpty()) true else { SystemClock.sleep(80); false }
                })
                val after=Repository(context).also { it.load() }.state.value
                assertEquals(setOf(dancer),after.enabledPetKinds)
                assertEquals(mapOf(dancer to PixelPet.MIO.name),after.activePets)
                val scroll=generateSequence(node(app.getString(R.string.macro_dancer))) { it.parent }.first { it.isScrollable }
                assertTrue(scroll.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                Thread.sleep(550)
                click(app.getString(R.string.dancer_aoi))
                assertTrue((1..25).any {
                    if(repo.state.value.activePets[dancer]==PixelPet.AOI.name) true else { SystemClock.sleep(80); false }
                })
                repo.togglePet(dancer,PixelPet.AOI.name)
                val hidden=Repository(context).also { it.load() }.state.value
                assertNull(hidden.activePets[dancer])
                assertEquals(PixelPet.AOI.name,hidden.preferredDancer)
                assertTrue(scroll.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD))
                Thread.sleep(550)
                click(label)
                assertTrue("The switch enables the pet macros again",(1..25).any {
                    if(cat in repo.state.value.enabledPetKinds.orEmpty()) true else { SystemClock.sleep(80); false }
                })
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun petsAppearAboveTheGroupDialog() = runBlocking<Unit> {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(target.cacheDir.toPath(),"group-pets").toFile()
        val context=object:ContextWrapper(target) { override fun getFilesDir()=root }
        try {
            val repo=Repository(context).also { it.load() }
            val group=app.submarine.core.SubGroup(app.submarine.core.newId(),repo.identity.id,"Group pets",setOf(repo.identity.id))
            val state=app.submarine.core.VaultState(groups=listOf(group),petMacrosEnabled=true,showComposerMacros=true)
            val chosen=mutableStateOf(PixelPet.CAT)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                    androidx.compose.runtime.CompositionLocalProvider(app.submarine.ui.LocalPixelPetMacro provides
                        PixelPetMacro(chosen.value) { chosen.value=it }) {
                        app.submarine.ui.GroupPage(repo,state,group.id,open={},save={},forward={},close={})
                    }
                } } }
                for(pet in PixelPet.entries) {
                    scenario.onActivity { chosen.value=pet }
                    assertNotNull(node(target.getString(pet.touch)))
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun seatedCharacterFollowsMessageUntilItLeavesHistory() {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val scene=DancerScene()
        val offset=mutableStateOf(280.dp)
        val visible=mutableStateOf(true)
        val label=target.getString(PixelPet.AOI.touch)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                androidx.compose.runtime.CompositionLocalProvider(LocalDancerScene provides scene) {
                    Box(Modifier.fillMaxSize()) {
                        if(visible.value) Box(Modifier.offset(y=offset.value).size(145.dp,72.dp).dancerTarget("row"))
                        ConversationPets(setOf(PixelPet.AOI),rememberPixelPetTaps())
                    }
                }
            } } }
            fun position()=Rect().also(checkNotNull(node(label))::getBoundsInScreen)
            position()
            scenario.onActivity { scene.sit("row") }
            Thread.sleep(350)
            val before=position()
            val oldTop=checkNotNull(scene.seatBounds).top
            scenario.onActivity { offset.value=200.dp }
            Thread.sleep(350)
            val after=position()
            val newTop=checkNotNull(scene.seatBounds).top
            assertTrue("The character must follow the message",kotlin.math.abs((after.top-before.top)-(newTop-oldTop))<=2f)
            scenario.onActivity { visible.value=false }
            Thread.sleep(200)
            assertNull(scene.seatId)
            assertNull(scene.seatBounds)
        }
    }

    @Test fun sleepingCharactersStayAtSamePositionThroughGroupTransition() = runBlocking<Unit> {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(target.cacheDir.toPath(),"group-entry-pets").toFile()
        val context=object:ContextWrapper(target) { override fun getFilesDir()=root }
        try {
            val repo=Repository(context).also { it.load() }
            val group=app.submarine.core.SubGroup(app.submarine.core.newId(),repo.identity.id,"Group entry",setOf(repo.identity.id))
            val state=app.submarine.core.VaultState(groups=listOf(group),petMacrosEnabled=true,showComposerMacros=true)
            val open=mutableStateOf(false)
            val pets=setOf(PixelPet.CAT,PixelPet.OCTOPUS,PixelPet.AOI)
            val wake=target.getString(R.string.pixel_pet_wake)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                    val taps=rememberPixelPetTaps()
                    Box(Modifier.fillMaxSize()) {
                        if(open.value) app.submarine.ui.GroupPage(repo,state,group.id,open={},save={},forward={},
                            inlineGroup=true,close={open.value=false})
                        ConversationPets(pets,taps)
                    }
                } } }
                val labels=pets.map { target.getString(it.touch) }
                for(label in labels) {
                    assertTrue(checkNotNull(node(label)).performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
                }
                Thread.sleep(500)
                fun positions()=labels.map { label ->
                    val character=checkNotNull(node(label))
                    assertTrue(character.actionList.any { it.label==wake })
                    Rect().also(character::getBoundsInScreen)
                }
                val before=positions()
                scenario.onActivity { open.value=true }
                assertNotNull(node(group.title))
                assertEquals(before,positions())
                scenario.onActivity { it.onBackPressedDispatcher.onBackPressed() }
                Thread.sleep(500)
                assertFalse(open.value)
                assertEquals(before,positions())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun macroPetsSwitchSleepWakeAndFollowTapsWithoutConsumingThem() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext
        val selected=mutableStateOf<PixelPet?>(null)
        val buttonPresses=java.util.concurrent.atomic.AtomicInteger()
        val menu=app.getString(R.string.macro_title)
        val tapTarget="Tap target"
        val wake=app.getString(R.string.pixel_pet_wake)
        val ball=app.getString(R.string.pixel_pet_ball)
        val pearl=app.getString(R.string.pixel_octopus_pearl)
        fun bounds(label:String)=Rect().also(checkNotNull(node(label),{label})::getBoundsInScreen)
        fun waitFor(check:()->Boolean)= (1..25).any { if(check()) true else { SystemClock.sleep(80); false } }
        fun sleeping(label:String)=node(label)?.actionList.orEmpty().any { it.label==wake }
        fun gesture(points:List<Pair<Float,Float>>) {
            val time=SystemClock.uptimeMillis()
            points.forEachIndexed { index,(x,y) ->
                val action=when(index) {
                    0 -> MotionEvent.ACTION_DOWN
                    points.lastIndex -> MotionEvent.ACTION_UP
                    else -> MotionEvent.ACTION_MOVE
                }
                MotionEvent.obtain(time,SystemClock.uptimeMillis(),action,x,y,0)
                    .also { try { ins.sendPointerSync(it) } finally { it.recycle() } }
                SystemClock.sleep(25)
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                val taps=rememberPixelPetTaps()
                Box(Modifier.fillMaxSize().observePixelPetTaps(taps)) {
                    MacroVariablePicker(null,pixelPet=PixelPetMacro(selected.value) { pet ->
                        selected.value=pet.takeUnless { it==selected.value }
                    },insert={})
                    Button(onClick={buttonPresses.incrementAndGet()},modifier=Modifier.align(Alignment.Center)) { Text(tapTarget) }
                    selected.value?.let { pet -> key(pet) { PixelPetOverlay(pet,Modifier.matchParentSize(),taps) } }
                }
            } } }
            for(pet in listOf(PixelPet.CAT,PixelPet.OCTOPUS)) {
                val petLabel=app.getString(pet.touch)
                click(menu)
                click(app.getString(pet.show))
                val target=checkNotNull(node(petLabel))
                assertTrue(target.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
                assertTrue("Long press puts the pet to sleep",waitFor { sleeping(petLabel) })
                click(petLabel)
                assertTrue("Tapping the pet wakes it",waitFor { !sleeping(petLabel) })
                val center=bounds(tapTarget)
                val initial=bounds(petLabel)
                val buttonPoint=center.exactCenterX() to center.exactCenterY()
                gesture(listOf(buttonPoint,buttonPoint))
                assertTrue("A screen tap still reaches the underlying button",waitFor { buttonPresses.get()==pet.ordinal+1 })
                if(pet==PixelPet.CAT) {
                    assertNotNull("A tap tosses the ball",node(ball))
                    assertTrue("The cat runs after the ball",waitFor {
                        kotlin.math.abs(bounds(petLabel).centerX()-initial.centerX())>initial.width()/3
                    })
                    if(android.os.Build.VERSION.SDK_INT>=30) {
                        val juggling=app.getString(R.string.pixel_cat_juggle)
                        assertTrue("The cat juggles the ball after catching it",waitFor { node(petLabel)?.stateDescription==juggling })
                    }
                    click(ball)
                    assertNotNull(node(ball))
                    val startX=center.exactCenterX()*.32f
                    val y=center.exactCenterY()*.55f
                    gesture(listOf(startX to y,center.exactCenterX()*.68f to y,center.exactCenterX() to y))
                    assertNotNull("A fast swipe flicks the ball",node(ball))
                } else {
                    assertNotNull("A tap tosses the pearl",node(pearl))
                    assertTrue("The octopus swims to the pearl",waitFor {
                        kotlin.math.abs(bounds(petLabel).centerX()-initial.centerX())>initial.width()/3
                    })
                    if(android.os.Build.VERSION.SDK_INT>=30) {
                        val tossing=app.getString(R.string.pixel_octopus_toss_pearl)
                        assertTrue("The octopus passes the pearl between its arms",waitFor { node(petLabel)?.stateDescription==tossing })
                    }
                }
            }
            assertNull(node(app.getString(R.string.pixel_cat_touch)))
            click(menu)
            click(app.getString(R.string.pixel_octopus_hide))
            assertNull(node(app.getString(R.string.pixel_octopus_touch)))
        }
    }

    @Test fun stationaryPetKeepsItsPositionWhenKeyboardAppears() {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext
        val label=app.getString(R.string.pixel_cat_touch)
        val imeVisible=java.util.concurrent.atomic.AtomicBoolean()
        val focusInput=mutableStateOf(false)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                val requester=remember { FocusRequester() }
                val keyboard=LocalSoftwareKeyboardController.current
                val density=LocalDensity.current
                val ime=WindowInsets.ime
                LaunchedEffect(ime,density) {
                    snapshotFlow { ime.getBottom(density)>0 }.collect(imeVisible::set)
                }
                LaunchedEffect(focusInput.value) {
                    if(focusInput.value) {
                        requester.requestFocus()
                        keyboard?.show()
                    }
                }
                Box(Modifier.fillMaxSize()) {
                    TextField("",{},modifier=Modifier.align(Alignment.TopCenter).focusRequester(requester))
                    PixelPetOverlay(PixelPet.CAT,Modifier.matchParentSize())
                }
            } } }
            val cat=checkNotNull(node(label))
            assertTrue(cat.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
            val wake=app.getString(R.string.pixel_pet_wake)
            assertTrue((1..25).any {
                if(node(label)?.actionList.orEmpty().any { it.label==wake }) true else { SystemClock.sleep(80); false }
            })
            val before=Rect().also(checkNotNull(node(label))::getBoundsInScreen)
            scenario.onActivity { focusInput.value=true }
            assertTrue("Keyboard appeared",(1..40).any { if(imeVisible.get()) true else { SystemClock.sleep(80); false } })
            SystemClock.sleep(430)
            val after=Rect().also(checkNotNull(node(label))::getBoundsInScreen)
            assertEquals("IME height must not change the sprite position",before,after)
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
            repo.showComposerMacros(true)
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
