package app.submarine

import android.content.ContextWrapper
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.EncryptedFiles
import app.submarine.data.Repository
import app.submarine.net.digest
import app.submarine.ui.AttachmentPreview
import app.submarine.ui.MediaViewer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class MediaPreviewLifecycleTest {
    @Test fun photosPreserveTheirAspectRatiosWithoutCropping() = runBlocking<Unit> {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(target.cacheDir.toPath(),"photo-proportions").toFile()
        val context=object:ContextWrapper(target) { override fun getFilesDir()=root }
        try {
            val repo=Repository(context).also { it.load() }
            val sizes=listOf(90 to 160,120 to 120,160 to 90)
            val photos=sizes.mapIndexed { index,(width,height) ->
                val bitmap=android.graphics.Bitmap.createBitmap(width,height,android.graphics.Bitmap.Config.ARGB_8888)
                val bytes=java.io.ByteArrayOutputStream().use {
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)
                    bitmap.recycle()
                    it.toByteArray()
                }
                Attachment(newId(),"photo-$index.png","image/png",bytes.size,digest(bytes)).also {
                    EncryptedFiles(context).write("file-${repo.identity.id}-${it.id}",bytes)
                }
            }
            fun findPhoto(view:android.view.View,name:String):android.widget.ImageView? {
                if(view is android.widget.ImageView && view.contentDescription==name) return view
                if(view is android.view.ViewGroup) {
                    for(index in 0 until view.childCount) findPhoto(view.getChildAt(index),name)?.let { return it }
                }
                return null
            }
            val current=mutableStateOf(0)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme {
                    androidx.compose.runtime.key(current.value) { AttachmentPreview(repo,repo.identity.id,photos[current.value]) {} }
                } } }
                for((index,photo) in photos.withIndex()) {
                    scenario.onActivity { current.value=index }
                    var verified=false
                    for(attempt in 0 until 40) {
                        Thread.sleep(100)
                        scenario.onActivity { activity ->
                            val image=findPhoto(activity.window.decorView,photo.name) ?: return@onActivity
                            val drawable=image.drawable ?: return@onActivity
                            if(image.width==0 || image.height==0) return@onActivity
                            val (width,height)=sizes[index]
                            assertEquals(width.toFloat()/height,image.width.toFloat()/image.height,.012f)
                            val rect=android.graphics.RectF(drawable.bounds)
                            image.imageMatrix.mapRect(rect)
                            assertTrue("The whole photo must be visible: $rect",
                                rect.left>=-1f && rect.top>=-1f && rect.right<=image.width+1f && rect.bottom<=image.height+1f)
                            verified=true
                        }
                        if(verified) break
                    }
                    assertTrue("Photo preview did not load for ${photo.name}",verified)
                }
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun squareGifFitsChatBeforeAndAfterFirstPlayback() = runBlocking<Unit> {
        val ins=InstrumentationRegistry.getInstrumentation()
        val app=ins.targetContext
        val root=File(app.cacheDir,"square-gif-"+newId()).apply { mkdirs() }
        val context=object:ContextWrapper(app){override fun getFilesDir()=root}
        try {
            val repo=Repository(context).also { it.load() }
            val bytes=ins.context.assets.open("preview-animation.gif").use { it.readBytes() }
            val file=Attachment(newId(),"square.gif","image/gif",bytes.size,digest(bytes))
            EncryptedFiles(context).write("file-${repo.identity.id}-${file.id}",bytes)
            repo.send(repo.identity.id,"Подпись",attachment=file)
            val history=messages(repo.state.value,repo.identity.id,repo.identity.id)
            val page=mutableStateOf(0)
            val opens=java.util.concurrent.atomic.AtomicInteger()
            val blocked=kotlinx.coroutines.CompletableDeferred<Unit>()
            val release=kotlinx.coroutines.CompletableDeferred<Unit>()
            val cacheJob=launch(kotlinx.coroutines.Dispatchers.IO) {
                repo.attachmentCache.load(repo.identity.id,file.copy(id=newId()),false) {
                    blocked.complete(Unit)
                    kotlinx.coroutines.withTimeout(15000) { release.await() }
                    bytes
                }
            }
            blocked.await()
            fun image(view:android.view.View):android.widget.ImageView? {
                if(view is android.widget.ImageView && (view.contentDescription?.startsWith("GIF:")==true || view.contentDescription==file.name)) return view
                if(view is android.view.ViewGroup) for(i in 0 until view.childCount) image(view.getChildAt(i))?.let { return it }
                return null
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent { MaterialTheme { androidx.compose.runtime.key(page.value) {
                    ChatScreen(repo,repo.identity.id,null,history,null,"",{},"",false,emptyList(),false,back={},cancel={},attach={},send={},call={},exportHistory={},clearHistory={},replySelection={},forwardSelection={},selected=emptySet(),toggle={},clearSelection={},deleteSelection={},editSelection={},menu={},open={opens.incrementAndGet()},save={},info={})
                } } } }
                try {
                    fun find(node:android.view.accessibility.AccessibilityNodeInfo?,label:String):android.view.accessibility.AccessibilityNodeInfo? {
                        if(node==null || node.contentDescription?.contains(label)==true) return node
                        for(i in 0 until node.childCount) find(node.getChild(i),label)?.let { return it }
                        return null
                    }
                    var tapped=false
                    for(i in 0 until 40) {
                        if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                        var node=find(ins.uiAutomation.rootInActiveWindow,"Воспроизвести GIF")
                        while(node!=null && !node.isClickable) node=node.parent
                        if(node?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)==true) { tapped=true; break }
                        Thread.sleep(100)
                    }
                    assertTrue("GIF loading frame must handle the first tap",tapped)
                    if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                    assertNotNull(find(ins.uiAutomation.rootInActiveWindow,"Подготовка GIF"))
                } finally { release.complete(Unit) }
                cacheJob.join()
                for(pass in 0..1) {
                    scenario.onActivity { page.value=pass }
                    var verified=false
                    for(attempt in 0..59) {
                        Thread.sleep(100)
                        scenario.onActivity { activity ->
                            val view=image(activity.window.decorView) ?: return@onActivity
                            val drawable=view.drawable ?: return@onActivity
                            if(view.width==0 || (drawable is android.graphics.drawable.AnimatedImageDrawable)!=(pass==0)) return@onActivity
                            if(drawable is android.graphics.drawable.AnimatedImageDrawable) assertEquals(2,drawable.repeatCount)
                            assertEquals("Square GIF frame",view.width,view.height)
                            val rect=android.graphics.RectF(drawable.bounds)
                            view.imageMatrix.mapRect(rect)
                            assertTrue("Full frame visible: "+rect,rect.left>=-1 && rect.top>=-1 && rect.right<=view.width+1 && rect.bottom<=view.height+1)
                            ins.sendStatus(2,android.os.Bundle().apply { putString("gifFrame","pass=$pass ${view.width}x${view.height}") })
                            verified=true
                        }
                        if(verified) break
                    }
                    assertTrue("Missing GIF in chat, pass="+pass,verified)
                }
                scenario.onActivity { activity ->
                    val view=requireNotNull(image(activity.window.decorView))
                    view.performClick(); view.performClick()
                }
                var replaying=false
                for(i in 0 until 40) {
                    scenario.onActivity { activity -> replaying=(image(activity.window.decorView)?.drawable as? android.graphics.drawable.AnimatedImageDrawable)?.isRunning==true }
                    if(replaying) break
                    Thread.sleep(40)
                }
                assertTrue("Cached still should restart playback",replaying)
                assertEquals(0,opens.get())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun gifWithCaptionSurvivesViewerBackAndRepeatedRemoval() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val root = File(app.cacheDir,"media-lifecycle-${newId()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) {
            override fun getFilesDir() = File(root,"files").apply { mkdirs() }
            override fun getCacheDir() = File(root,"cache").apply { mkdirs() }
        }
        try {
            val repo = Repository(context); repo.load()
            val bytes = instrumentation.context.assets.open("preview-animation.gif").use { it.readBytes() }
            val attachment = Attachment(newId(),"fixture.gif","image/gif",bytes.size,digest(bytes))
            EncryptedFiles(context).write("file-${repo.identity.id}-${attachment.id}",bytes)
            repo.send(repo.identity.id,"GIF с текстом",attachment = attachment)
            val message = messages(repo.state.value,repo.identity.id,repo.identity.id).single()
            val show = mutableStateOf(true); val viewer = mutableStateOf(false); val text = mutableStateOf("Подпись")
            var saves=0
            fun click(label:String) {
                fun find(node:android.view.accessibility.AccessibilityNodeInfo?):android.view.accessibility.AccessibilityNodeInfo? {
                    if(node==null) return null
                    if(node.text?.toString()==label || node.contentDescription?.toString()==label) return node
                    for(i in 0 until node.childCount) find(node.getChild(i))?.let { return it }
                    return null
                }
                repeat(30) {
                    if(android.os.Build.VERSION.SDK_INT>=33) instrumentation.uiAutomation.clearCache()
                    var node=find(instrumentation.uiAutomation.rootInActiveWindow)
                    while(node!=null && !node.isClickable) node=node.parent
                    if(node?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)==true) return
                    Thread.sleep(100)
                }
                error("Missing viewer action: $label")
            }
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        Column {
                            if(show.value) AttachmentPreview(repo,repo.identity.id,attachment) { viewer.value = true }
                            OutlinedTextField(text.value,{ text.value = it })
                        }
                        if(viewer.value) MediaViewer(repo,message,{ viewer.value = false },{saves++}, {})
                    }
                } }
                repeat(6) { attempt ->
                    instrumentation.runOnMainSync { show.value = true; text.value = "Подпись $attempt" }
                    Thread.sleep(250)
                    instrumentation.runOnMainSync { viewer.value = true }
                    Thread.sleep(250)
                    if(attempt==0) {
                        click("Ещё"); click("Сохранить"); instrumentation.waitForIdleSync()
                        instrumentation.runOnMainSync { assertEquals(1,saves) }
                        Thread.sleep(350)
                    }
                    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                    Thread.sleep(250)
                    instrumentation.waitForIdleSync()
                    instrumentation.runOnMainSync { assertFalse(viewer.value); show.value = false }
                    Thread.sleep(150)
                }
            }
            instrumentation.waitForIdleSync()
        } finally {
            check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile); root.deleteRecursively()
        }
    }
}
