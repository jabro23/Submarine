package app.submarine
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.customFontFile
import app.submarine.data.Repository
import app.submarine.data.IncomingEventResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
class SettingsPersistenceTest {
 @Test fun reactionSizeSurvivesReload() = runBlocking {
  val app=InstrumentationRegistry.getInstrumentation().targetContext
  val directory=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"reaction-size").toFile()
  val context=object:ContextWrapper(app) { override fun getFilesDir()=directory }
  try {
   val repo=Repository(context).also { it.load() }
   assertFalse(repo.state.value.largeReactions)
   assertTrue(repo.state.value.separateReactions)
   repo.largeReactions(true)
   repo.separateReactions(false)
   val restored=Repository(context).also { it.load() }
   assertTrue(restored.state.value.largeReactions)
   assertFalse(restored.state.value.separateReactions)
  } finally { directory.deleteRecursively() }
 }

 @Test fun customFontSurvivesReloadAndCanBeReselected() = runBlocking {
  val app = InstrumentationRegistry.getInstrumentation().targetContext
  val directory = File(app.cacheDir, "font-test-${newId()}").apply { mkdirs() }
  val ctx = object : ContextWrapper(app) { override fun getFilesDir() = directory }
  val source = File(File(app.cacheDir, "exports").apply { mkdirs() }, "Serif-${newId()}.ttf")
  val uri = androidx.core.content.FileProvider.getUriForFile(app, "${app.packageName}.files", source)
  try {
   File("/system/fonts/NotoSerif-Regular.ttf").copyTo(source)
   val repo = Repository(ctx)
   repo.load()
   repo.importFont(uri)
   val style = repo.state.value.fontStyle
   val installed = requireNotNull(customFontFile(ctx, style))
   assertEquals(source.name, repo.state.value.customFontName)
   source.writeText("Не шрифт")
   assertTrue(runCatching { repo.importFont(uri) }.isFailure)
   assertEquals(style, repo.state.value.fontStyle)
   assertTrue(installed.isFile)
   val restored = Repository(ctx)
   restored.load()
   assertEquals(style, restored.state.value.fontStyle)
   restored.typography(1.2f, "system", false)
   restored.typography(1.3f, restored.state.value.customFontStyle, true)
   assertEquals(style, restored.state.value.fontStyle)
   File("/system/fonts/Roboto-Regular.ttf").copyTo(source, overwrite = true)
   restored.importFont(uri)
   assertFalse(installed.exists())
   assertNotEquals(style, restored.state.value.fontStyle)
  } finally {
   source.delete()
   check(directory.canonicalFile.parentFile == app.cacheDir.canonicalFile)
   directory.deleteRecursively()
  }
 }
 @Test fun removalStopsQueueAndPreservesOptionalHistory() = runBlocking {
  val app = InstrumentationRegistry.getInstrumentation().targetContext
  val directory = File(app.cacheDir,"settings-test-${newId()}").apply { mkdirs() }
  val ctx = object: ContextWrapper(app) { override fun getFilesDir() = directory }
  try {
   val repo = Repository(ctx); repo.load()
   val id = "d".repeat(64); val invitation = Invitation(fingerprint = id,name = "Fixture",hosts = listOf("127.0.0.1"))
   repo.addPeer(invitation,"127.0.0.1"); repo.send(id,"queued fixture")
   val image = File(File(app.cacheDir,"exports").apply { mkdirs() },"wallpaper-fixture-${newId()}.png")
   try {
    val bitmap = android.graphics.Bitmap.createBitmap(32,32,android.graphics.Bitmap.Config.ARGB_8888)
    bitmap.eraseColor(android.graphics.Color.CYAN)
    image.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it) }; bitmap.recycle()
    repo.wallpaper(true,androidx.core.content.FileProvider.getUriForFile(app,"${app.packageName}.files",image))
    val saved = Repository(ctx); saved.load(); assertTrue(saved.state.value.listWallpaper.isNotEmpty())
    assertTrue(saved.wallpaperBytes(saved.state.value.listWallpaper).isNotEmpty())
    saved.wallpaper(true,null); assertEquals("",saved.state.value.listWallpaper)
   } finally { image.delete() }
   repo.palette("violet"); repo.visualEffect("glass"); repo.removePeer(id,false)
   assertTrue(repo.state.value.outbox.isEmpty()); assertTrue(repo.state.value.peers.isEmpty())
   assertEquals(1,messages(repo.state.value,id,repo.identity.id).size)
   assertEquals(IncomingEventResult.RetryLater,repo.receive(id,Packet(name = "Fixture",status = "",event = Event(chatId = id,origin = id,text = "late"))))
   repo.themeMode("light")
   val restored = Repository(ctx)
   assertEquals("violet",restored.state.value.themePalette)
   assertEquals("light",restored.state.value.themeMode)
   restored.load(); assertEquals("glass",restored.state.value.visualEffect); assertEquals("violet",restored.state.value.themePalette)
   restored.addPeer(invitation,"127.0.0.1"); assertEquals(1,messages(restored.state.value,id,repo.identity.id).size)
   assertTrue(restored.state.value.outbox.isEmpty())
   restored.removePeer(id,true); assertTrue(restored.state.value.events.isEmpty())
   restored.visualEffect("off"); assertTrue(runCatching { restored.visualEffect("blur+glass") }.isFailure)
  } finally { check(directory.canonicalFile.parentFile == app.cacheDir.canonicalFile); directory.deleteRecursively() }
 }
}
