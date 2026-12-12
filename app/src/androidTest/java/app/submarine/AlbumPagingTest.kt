package app.submarine

import android.content.ContextWrapper
import android.graphics.Bitmap
import android.view.MotionEvent
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.EncryptedFiles
import app.submarine.data.Repository
import app.submarine.net.digest
import app.submarine.ui.MediaViewer
import app.submarine.ui.ConversationAttachments
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

class AlbumPagingTest {
    @Test fun attachmentTabsResizeInsideTheSameWindow() = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val root=kotlin.io.path.createTempDirectory(ins.targetContext.cacheDir.toPath(),"attachment-tabs-").toFile()
        val context=object:ContextWrapper(ins.targetContext){ override fun getFilesDir()=root }
        try {
            val repo=Repository(context).also { it.load() }
            val rows=List(16) {
                val file=Attachment(newId(),"video-$it.mp4","video/mp4",1,digest(byteArrayOf(1)))
                Message(Event(chatId=repo.identity.id,origin=repo.identity.id,attachment=file),"",false,false,true,false)
            }
            ActivityScenario.launch(MainActivity::class.java).use { screen ->
                screen.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        ConversationAttachments(repo,rows,null,close={},open={},openPhoto={_,_->},jump={})
                    }
                } }
                val title=context.getString(R.string.conversation_attachments)
                val empty=context.getString(R.string.attachments_empty)
                val videos=context.getString(R.string.attachments_category_count,
                    context.getString(R.string.attachments_videos),rows.size)
                val photos=context.getString(R.string.attachments_category_count,
                    context.getString(R.string.attachments_photos),0)
                fun find(node:android.view.accessibility.AccessibilityNodeInfo?,label:String):android.view.accessibility.AccessibilityNodeInfo? {
                    if(node==null || node.text?.toString()==label) return node
                    for(index in 0 until node.childCount) find(node.getChild(index),label)?.let { return it }
                    return null
                }
                fun control(label:String):android.view.accessibility.AccessibilityNodeInfo {
                    repeat(45) {
                        if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                        find(ins.uiAutomation.rootInActiveWindow,label)?.let { return it }
                        Thread.sleep(100)
                    }
                    error("Missing attachment control: $label")
                }
                fun click(label:String) {
                    var node=control(label)
                    while(!node.isClickable && node.parent!=null) node=node.parent
                    assertTrue(node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
                }
                fun bounds(node:android.view.accessibility.AccessibilityNodeInfo)=android.graphics.Rect().also(node::getBoundsInScreen)
                fun window()=bounds(checkNotNull(ins.uiAutomation.rootInActiveWindow))
                control(empty)
                Thread.sleep(350)
                val shortTitle=bounds(control(title))
                val initialWindow=window()
                click(videos)
                control("video-15.mp4")
                Thread.sleep(350)
                val tallTitle=bounds(control(title))
                assertTrue("The taller tab should expand around the window center",tallTitle.top<shortTitle.top)
                org.junit.Assert.assertEquals(initialWindow,window())
                click(photos)
                control(empty)
                Thread.sleep(350)
                org.junit.Assert.assertEquals(shortTitle,bounds(control(title)))
                org.junit.Assert.assertEquals(initialWindow,window())
            }
        } finally { root.deleteRecursively() }
    }

    @Test fun swipeForwardAndBackSelectsTheDisplayedPhoto() = runBlocking {
        val ins=InstrumentationRegistry.getInstrumentation()
        val root=File(ins.targetContext.cacheDir,"pager-"+newId()).apply {mkdirs()}
        val context=object:ContextWrapper(ins.targetContext){override fun getFilesDir()=root}
        try {
            val repo=Repository(context); repo.load()
            for((index,color) in listOf(android.graphics.Color.BLUE,android.graphics.Color.GREEN).withIndex()) {
                val bitmap=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(color)
                val bytes=ByteArrayOutputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it); it.toByteArray()}
                bitmap.recycle()
                val f=Attachment(newId(),"sample-$index.png","image/png",bytes.size,digest(bytes))
                EncryptedFiles(context).write("file-"+repo.identity.id+"-"+f.id,bytes)
                repo.send(repo.identity.id,"",attachment=f)
            }
            val pages=messages(repo.state.value,repo.identity.id,repo.identity.id)
            val selected=mutableStateOf<Message?>(null)
            val library=mutableStateOf(true)
            ActivityScenario.launch(MainActivity::class.java).use { screen ->
                screen.onActivity { activity -> activity.setContent {
                    MaterialTheme {
                        if(library.value) ConversationAttachments(repo,pages,null,close={library.value=false},open={},
                            openPhoto={message,_->selected.value=message},viewerOpen=selected.value!=null,jump={})
                        selected.value?.let { message ->
                            MediaViewer(repo,message,{selected.value=null},{},{},pages=pages,author={it.base.origin},
                                forward={},jump={},delete={})
                        }
                    }
                } }
                fun control(label:String):android.view.accessibility.AccessibilityNodeInfo {
                    fun find(node:android.view.accessibility.AccessibilityNodeInfo?):android.view.accessibility.AccessibilityNodeInfo? {
                        if(node==null) return null
                        if(node.text?.toString()==label || node.contentDescription?.toString()==label) return node
                        for(index in 0 until node.childCount) find(node.getChild(index))?.let { return it }
                        return null
                    }
                    repeat(45) {
                        if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
                        find(ins.uiAutomation.rootInActiveWindow)?.let { return it }
                        Thread.sleep(100)
                    }
                    error("Missing viewer control: $label")
                }
                fun click(label:String) {
                    var node=control(label)
                    while(!node.isClickable && node.parent!=null) node=node.parent
                    assertTrue(node.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK))
                }
                click("sample-0.png")
                Thread.sleep(850)
                val d=context.resources.displayMetrics
                fun swipe(left:Boolean) {
                    val down=android.os.SystemClock.uptimeMillis()
                    for(i in 0..12) {
                        val fraction=i/12f
                        val x=d.widthPixels*(if(left) .8f-.6f*fraction else .2f+.6f*fraction)
                        val e=MotionEvent.obtain(down,android.os.SystemClock.uptimeMillis(),when(i){0->0;12->1;else->2},x,d.heightPixels*.5f,0)
                        ins.sendPointerSync(e); e.recycle(); Thread.sleep(18)
                    }
                }
                fun checkCurrent(index:Int) {
                    fun markPixel(label:Int):Int {
                        val bounds=android.graphics.Rect().also(control(context.getString(label))::getBoundsInScreen)
                        val frame=checkNotNull(ins.uiAutomation.takeScreenshot())
                        try { return frame.getPixel(bounds.centerX(),bounds.centerY()) }
                        finally { frame.recycle() }
                    }
                    val border=markPixel(R.string.image_add_bookmark)
                    click(context.getString(R.string.image_add_bookmark))
                    control(context.getString(R.string.image_bookmark_added))
                    org.junit.Assert.assertEquals(listOf(pages[index].base.id),repo.state.value.chatFavorites[repo.identity.id].orEmpty())
                    Thread.sleep(200)
                    val fill=markPixel(R.string.image_remove_bookmark)
                    assertTrue("The filled icon changes the center pixels",
                        listOf(0,8,16).sumOf { kotlin.math.abs((fill ushr it and 255)-(border ushr it and 255)) }>30)
                    click(context.getString(R.string.image_remove_bookmark))
                    control(context.getString(R.string.image_bookmark_removed))
                    assertTrue(repo.state.value.chatFavorites[repo.identity.id].orEmpty().isEmpty())
                }
                swipe(true); Thread.sleep(420); checkCurrent(1)
                swipe(false); Thread.sleep(420); checkCurrent(0)
                click(context.getString(R.string.ui_more))
                for(action in listOf(R.string.ui_forward,R.string.attachments_jump,R.string.ui_information,R.string.ui_delete_2)) {
                    control(context.getString(action))
                }
                ins.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                control(context.getString(R.string.image_add_bookmark))
                ins.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
                control(context.getString(R.string.conversation_attachments))
                assertTrue(library.value)
            }
        } finally {check(root.canonicalFile.parentFile==ins.targetContext.cacheDir.canonicalFile); root.deleteRecursively()}
    }
}
