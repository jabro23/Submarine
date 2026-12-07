package app.submarine
import android.content.ContextWrapper
import androidx.activity.compose.setContent
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.newId
import app.submarine.data.AppLock
import app.submarine.data.Repository
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AppLockTest {
 @Test fun lockedGateHidesContentUntilVerified() = runBlocking<Unit> {
  val ins = InstrumentationRegistry.getInstrumentation(); val target = ins.targetContext
  val root = File(target.cacheDir,"lock-ui-${newId()}").apply { mkdirs() }
  val context = object: ContextWrapper(target) { override fun getFilesDir() = root }
  fun has(node: android.view.accessibility.AccessibilityNodeInfo?,text: String): Boolean {
   if(node == null) return false
   if(node.text?.toString() == text) return true
   return (0 until node.childCount).any { has(node.getChild(it),text) }
  }
  suspend fun waitForText(text:String,visible:Boolean) = withTimeout(5_000) {
   while(has(ins.uiAutomation.rootInActiveWindow,text)!=visible) delay(50)
  }
  try {
   val initial = AppLock(context); initial.load(); initial.setPassword("","ui-fixture-password")
   val lock = AppLock(context); lock.load()
   androidx.test.core.app.ActivityScenario.launch(MainActivity::class.java).use { scenario ->
    var blockedTitle=""
    scenario.onActivity { activity ->
     blockedTitle=activity.getString(R.string.ui_app_blocked)
     activity.setContent { app.submarine.ui.AppLockGate(lock) { androidx.compose.material3.Text("PRIVATE-FIXTURE") } }
    }
    waitForText(blockedTitle,true)
    assertFalse(has(ins.uiAutomation.rootInActiveWindow,"PRIVATE-FIXTURE"))
    lock.unlock("ui-fixture-password")
    waitForText("PRIVATE-FIXTURE",true)
    withContext(Dispatchers.Main) { lock.screenOff(); lock.screenOn() }
    waitForText("PRIVATE-FIXTURE",false)
    waitForText(blockedTitle,true)
    assertFalse(has(ins.uiAutomation.rootInActiveWindow,"PRIVATE-FIXTURE"))
    scenario.onActivity { assertTrue(it.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0) }
   }
  } finally { check(root.canonicalFile.parentFile == target.cacheDir.canonicalFile); root.deleteRecursively() }
 }

 @Test fun pinLocksOnFreshLoadAndReplacesPasswordOnlyAfterVerification() = runBlocking<Unit> {
  val app=InstrumentationRegistry.getInstrumentation().targetContext
  val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"lock-pin-").toFile()
  val context=object:ContextWrapper(app) { override fun getFilesDir()=root }
  try {
   val initial=AppLock(context); initial.load()
   assertTrue(runCatching { initial.setPin("","123") }.isFailure)
   assertTrue(runCatching { initial.setPin("","12ab") }.isFailure)
   initial.setPassword("","original-password")
   assertTrue(runCatching { initial.setPin("wrong","0427") }.isFailure)
   initial.setPin("original-password","0427")
   val restarted=AppLock(context); restarted.load()
   assertTrue(restarted.state.value.locked)
   assertEquals(4,restarted.state.value.pinLength)
   assertTrue(runCatching { restarted.unlock("original-password") }.isFailure)
   restarted.unlock("0427")
   assertFalse(restarted.state.value.locked)
   restarted.setPassword("0427","replacement-password")
   val restored=AppLock(context); restored.load()
   assertEquals(0,restored.state.value.pinLength)
   assertTrue(restored.state.value.locked)
   restored.unlock("replacement-password")
   assertFalse(restored.state.value.locked)
  } finally { check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile); root.deleteRecursively() }
 }

 @Test fun passwordPersistenceTimeoutAndThrottle() = runBlocking<Unit> {
  val app = InstrumentationRegistry.getInstrumentation().targetContext
  val root = File(app.cacheDir,"lock-test-${newId()}").apply { mkdirs() }
  val context = object: ContextWrapper(app) { override fun getFilesDir() = root }
  try {
   val lock = AppLock(context); lock.load()
   assertTrue(lock.state.value.ready); assertFalse(lock.state.value.enabled)
   assertTrue(runCatching { lock.setPassword("","123") }.isFailure)
   lock.setPassword("","fixture-password"); assertTrue(lock.state.value.enabled)
   val restored = AppLock(context); restored.load(); assertTrue(restored.state.value.locked)
   assertTrue(runCatching { restored.unlock("wrong") }.isFailure); assertTrue(restored.state.value.locked)
   restored.unlock("fixture-password"); assertFalse(restored.state.value.locked)
   restored.timeout(30_000)
   withContext(Dispatchers.Main) { restored.screenOff(); restored.screenOn() }
   assertFalse(restored.state.value.locked); assertFalse(restored.state.value.covered)
   restored.timeout(0)
   withContext(Dispatchers.Main) { restored.screenOff(); restored.screenOn() }
   assertTrue(restored.state.value.locked)
   restored.unlock("fixture-password")
   assertTrue(runCatching { restored.setPassword("wrong","new-fixture-password") }.isFailure)
   restored.setPassword("fixture-password","new-fixture-password")
   assertTrue(runCatching { restored.disable("fixture-password") }.isFailure)
   restored.disable("new-fixture-password")
   val disabled = AppLock(context); disabled.load(); assertFalse(disabled.state.value.enabled)
   disabled.setPassword("","throttle-fixture")
   repeat(5) { assertTrue(runCatching { disabled.unlock("wrong") }.isFailure) }
   val throttled = AppLock(context); throttled.load()
   val failure = runCatching { throttled.unlock("throttle-fixture") }.exceptionOrNull()
   assertNotNull(failure); assertTrue(failure!!.message!!.contains("Подождите")); assertTrue(throttled.state.value.locked)
  } finally { check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile); root.deleteRecursively() }
 }
 @Test fun themeModeSurvivesReloadAndReadReceiptChanges() = runBlocking<Unit> {
  val app = InstrumentationRegistry.getInstrumentation().targetContext
  val root = File(app.cacheDir,"theme-test-${newId()}").apply { mkdirs() }
  val context = object: ContextWrapper(app) { override fun getFilesDir() = root }
  try {
   val repo = Repository(context); repo.load(); repo.themeMode("system")
   repo.setReadReceipts(false)
   val restored = Repository(context); restored.load(); assertEquals("system",restored.state.value.themeMode)
   assertTrue(runCatching { restored.themeMode("invalid") }.isFailure)
  } finally { check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile); root.deleteRecursively() }
 }
}
