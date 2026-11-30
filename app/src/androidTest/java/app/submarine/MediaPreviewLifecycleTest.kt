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
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class MediaPreviewLifecycleTest {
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
