package app.submarine
import android.content.ContextWrapper
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.ui.followGrowingTail
import app.submarine.ui.LatestMessagesButton
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.positionInWindow
import android.os.SystemClock
import android.view.MotionEvent
import androidx.compose.ui.unit.dp
import app.submarine.ui.rememberChatMeasurements
import app.submarine.ui.PlayerObstacles
import app.submarine.ui.LocalPlayerObstacles
import app.submarine.ui.MessageBubbleContent
import app.submarine.ui.SelectionHeaderExtension
import androidx.compose.runtime.CompositionLocalProvider
import app.submarine.data.Repository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
class ChatSelectionLayoutTest {
 @Test fun selectionPanelLeavesRoomAboveItAndPublishesItsBounds() {
  val selected=mutableStateOf(1)
  val obstacles=PlayerObstacles()
  var headerBottom=0f
  var expectedGap=0f
  ActivityScenario.launch(MainActivity::class.java).use { scenario ->
   scenario.onActivity { activity -> activity.setContent { MaterialTheme {
    val density=LocalDensity.current
    Column {
     Box(Modifier.fillMaxWidth().height(64.dp).onGloballyPositioned {
      headerBottom=it.boundsInWindow().bottom
      expectedGap=with(density) { 6.dp.toPx() }
     })
     CompositionLocalProvider(LocalPlayerObstacles provides obstacles) {
      SelectionHeaderExtension(selected.value,3,1,{},{}) {}
     }
    }
   } } }
   Thread.sleep(450)
   scenario.onActivity {
    val panel=checkNotNull(obstacles.selectionBounds)
    assertTrue(kotlin.math.abs(panel.top-headerBottom-expectedGap)<=1f)
    assertTrue(panel.bottom>panel.top)
    selected.value=0
   }
   Thread.sleep(450)
   scenario.onActivity { assertNull(obstacles.selectionBounds) }
  }
 }

 @Test fun changingTheGroupedBubbleWidthDoesNotReflowTheMessageText() {
  val joined=mutableStateOf(false)
  val bubbleWidths=mutableListOf<Int>()
  val textConstraints=mutableListOf<Int>()
  val lineBreaks=mutableListOf<List<Int>>()
  ActivityScenario.launch(MainActivity::class.java).use { scenario ->
   scenario.onActivity { activity -> activity.setContent { MaterialTheme {
    val expanded=with(LocalDensity.current) { 268.dp.roundToPx() }
    MessageBubbleContent(Modifier.widthIn(max=268.dp).onGloballyPositioned { bubbleWidths.add(it.size.width) },
     4.dp,"12:45",null,"Галочки",showFooterTime=!joined.value,runWidth=if(joined.value) expanded else 0) {
     Text("Длинная фраза проверяет, как переносится текст при объединении соседних сообщений.",
      Modifier.layout { measurable,constraints ->
       textConstraints.add(constraints.maxWidth)
       val text=measurable.measure(constraints)
       layout(text.width,text.height) { text.placeRelative(0,0) }
      }.widthIn(max=150.dp),onTextLayout={ result ->
       lineBreaks.add((0 until result.lineCount).map { result.getLineEnd(it) })
      })
    }
   } } }
   Thread.sleep(420)
   repeat(3) {
    scenario.onActivity { joined.value=true }
    Thread.sleep(290)
    scenario.onActivity { joined.value=false }
    Thread.sleep(290)
   }
   scenario.onActivity {
    assertTrue(bubbleWidths.toSet().size>1)
    assertEquals(1,textConstraints.toSet().size)
    assertTrue(lineBreaks.first().size>1)
    assertEquals(1,lineBreaks.toSet().size)
   }
  }
 }

 @Test fun latestMessagesButtonWidensWithoutMovingItsRightEdge() {
  org.junit.Assume.assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
  val compact=mutableStateOf(true)
  val sizes=mutableListOf<Pair<Int,Int>>()
  ActivityScenario.launch(MainActivity::class.java).use { scenario ->
   scenario.onActivity { activity -> activity.setContent { MaterialTheme {
    Box(Modifier.size(280.dp,80.dp)) {
     LatestMessagesButton(true,2,compact.value,Modifier.align(androidx.compose.ui.Alignment.CenterEnd)
      .onGloballyPositioned { bounds -> sizes.add(bounds.size.width to (bounds.positionInWindow().x+bounds.size.width).toInt()) }) {}
    }
   } } }
   Thread.sleep(500)
   scenario.onActivity {
    assertTrue(sizes.isNotEmpty())
    val settled=sizes.last()
    sizes.clear()
    sizes.add(settled)
    compact.value=false
   }
   Thread.sleep(500)
   scenario.onActivity {
    val first=sizes.first()
    val last=sizes.last()
    assertTrue("Expected several intermediate widths: $sizes",sizes.map { it.first }.distinct().size>3)
    assertTrue(last.first>first.first)
    assertTrue(sizes.all { kotlin.math.abs(it.second-last.second)<=1 })
   }
  }
 }

 @Test fun shortcutStripShowsBothEndsAndRestoresTheSavedPosition() {
  val context=InstrumentationRegistry.getInstrumentation().targetContext
  val preferences=context.getSharedPreferences("chat-shortcut-scroll",0)
  val key="test/${newId()}"
  preferences.edit().putInt(key,25).commit()
  val offsets=mutableListOf<Int>()
  var maximum=0
  try {
   ActivityScenario.launch(MainActivity::class.java).use { scenario ->
    scenario.onActivity { activity -> activity.setContent {
     val scroll=app.submarine.ui.rememberChatShortcutScroll(key)
     androidx.compose.runtime.LaunchedEffect(scroll) {
      androidx.compose.runtime.snapshotFlow { scroll.value to scroll.maxValue }.collect { (offset,limit) ->
       if(limit!=Int.MAX_VALUE) { offsets.add(offset); maximum=limit }
      }
     }
     Row(Modifier.width(90.dp).horizontalScroll(scroll)) {
      repeat(5) { Spacer(Modifier.size(48.dp)) }
     }
    } }
    Thread.sleep(2000)
    scenario.onActivity {
     val start=offsets.indexOf(0)
     val end=offsets.indexOf(maximum)
     assertTrue("Expected a visible preview from start to end: $offsets",maximum>25 && start>=0 && end>start)
     assertTrue(offsets.subList(start,end).distinct().size>2)
     assertEquals(25,offsets.last())
     assertEquals(25,preferences.getInt(key,-1))
    }
   }
  } finally { preferences.edit().remove(key).commit() }
 }

 @Test fun circleRecordingPausesAudioAndKeepsItsPosition() = runBlocking<Unit> {
  val target=InstrumentationRegistry.getInstrumentation().targetContext
  val root=kotlin.io.path.createTempDirectory(target.cacheDir.toPath(),"circle-audio-").toFile()
  val context=object:ContextWrapper(target){ override fun getFilesDir()=root }
  val audio=app.submarine.ui.SharedAudio
  val video=Any()
  try {
   val repo=Repository(context).also { it.load() }
   val size=160_000
   val pcm=java.nio.ByteBuffer.allocate(size+44).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
    put("RIFF".toByteArray()); putInt(size+36); put("WAVEfmt ".toByteArray()); putInt(16)
    putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
    put("data".toByteArray()); putInt(size)
   }.array()
   val track=Attachment(newId(),"silence.wav","audio/wav",pcm.size,app.submarine.net.digest(pcm))
   app.submarine.data.EncryptedFiles(context).write("file-${repo.identity.id}-${track.id}",pcm)
   ActivityScenario.launch(MainActivity::class.java).use { scenario ->
    try {
     scenario.onActivity { audio.play(it,repo,repo.identity.id,track,null) }
     Thread.sleep(800)
     var pausedAt=0
     scenario.onActivity {
      assertTrue(audio.playing)
      audio.recording(true)
      pausedAt=audio.position
      audio.toggle()
     }
     Thread.sleep(300)
     scenario.onActivity {
      assertFalse(audio.playing)
      assertEquals(pausedAt,audio.position)
      assertEquals(track.id,audio.fileId)
      audio.recording(false)
      assertFalse(audio.playing)
      audio.toggle()
      assertTrue(audio.playing)
      audio.videoPlayback(video,true)
      val videoPause=audio.position
      audio.videoPlayback(Any(),false)
      audio.toggle()
      assertFalse(audio.playing)
      assertEquals(videoPause,audio.position)
      assertEquals(track.id,audio.fileId)
      audio.videoPlayback(video,false)
      assertFalse(audio.playing)
      audio.toggle()
      assertTrue(audio.playing)
      var videoWasPaused=false
      audio.videoPlayback(video,true) { videoWasPaused=true; audio.videoPlayback(video,false) }
      audio.recording(true)
      assertTrue(videoWasPaused)
      assertFalse(audio.videoPlaying)
     }
    } finally { scenario.onActivity { audio.recording(false); audio.videoPlayback(video,false); audio.close() } }
   }
  } finally {
   check(root.canonicalFile.parentFile==target.cacheDir.canonicalFile)
   root.deleteRecursively()
  }
 }

 @Test fun audioPlayerSlidesDownWhenEditBadgeCloses() = runBlocking<Unit> {
  val target=InstrumentationRegistry.getInstrumentation().targetContext
  val root=kotlin.io.path.createTempDirectory(target.cacheDir.toPath(),"player-motion").toFile()
  val context=object:ContextWrapper(target){override fun getFilesDir()=root}
  val obstacles=PlayerObstacles()
  val frames=mutableListOf<Float>()
  val home=mutableStateOf(false)
  val settled=mutableStateOf(true)
  val incomingAtEnd=mutableStateOf(false)
  val groupOpen=mutableStateOf(false)
  val travel=app.submarine.ui.AudioMiniPlayerTravel()
  val overlay=app.submarine.ui.AudioMiniPlayerOverlay()
  val horizontalFrames=mutableListOf<Float>()
  var windowOffsetY=0
  fun playerTop()=requireNotNull(travel.lastPosition).y-windowOffsetY
  try {
   val repo=Repository(context).also { it.load() }
   val pcm=java.nio.ByteBuffer.allocate(1644).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
    put("RIFF".toByteArray()); putInt(1636); put("WAVEfmt ".toByteArray()); putInt(16)
    putShort(1); putShort(1); putInt(8000); putInt(16000); putShort(2); putShort(16)
    put("data".toByteArray()); putInt(1600)
   }.array()
   val track=Attachment(newId(),"silence.wav","audio/wav",pcm.size,app.submarine.net.digest(pcm))
   app.submarine.data.EncryptedFiles(context).write("file-${repo.identity.id}-${track.id}",pcm)
   ActivityScenario.launch(MainActivity::class.java).use { scenario ->
    try {
     scenario.onActivity { activity ->
      activity.setContent { CompositionLocalProvider(LocalPlayerObstacles provides obstacles,
          app.submarine.ui.LocalAudioMiniPlayerTravel provides travel,
          app.submarine.ui.LocalAudioMiniPlayerOverlay provides overlay) {
       Box(Modifier.fillMaxSize()) {
        if(home.value) app.submarine.ui.AudioMiniPlayerHomeAnchor(overlay,
            Modifier.align(androidx.compose.ui.Alignment.BottomEnd),settled=settled.value)
        else app.submarine.ui.ChatAudioMiniPlayer(incomingAtEnd.value,visible=settled.value)
        app.submarine.ui.AudioMiniPlayerLayer(overlay,positionEnabled=!groupOpen.value)
       }
       if(groupOpen.value) {
        val groupOverlay=androidx.compose.runtime.remember {
         app.submarine.ui.AudioMiniPlayerOverlay(overlay.anchor?.let { target ->
          target.copy(screenPosition=travel.lastPosition ?: target.screenPosition)
         })
        }
        androidx.compose.ui.window.Dialog(onDismissRequest={groupOpen.value=false}) {
         Box(Modifier.fillMaxSize()) { app.submarine.ui.AudioMiniPlayerLayer(groupOverlay,groupWindow=true) }
        }
       }
       androidx.compose.runtime.LaunchedEffect(track.id) { app.submarine.ui.SharedAudio.play(activity,repo,repo.identity.id,track,null) }
       val view=androidx.compose.ui.platform.LocalView.current
       androidx.compose.runtime.DisposableEffect(view) {
        val screen=IntArray(2).also(view::getLocationOnScreen)
        val window=IntArray(2).also(view::getLocationInWindow)
        windowOffsetY=screen[1]-window[1]
        val listen=android.view.ViewTreeObserver.OnPreDrawListener {
         travel.lastPosition?.let {
          frames.add(it.y-windowOffsetY)
          horizontalFrames.add(it.x)
         }
         true
        }
        view.viewTreeObserver.addOnPreDrawListener(listen)
        onDispose { view.viewTreeObserver.removeOnPreDrawListener(listen) }
       }
      } }
     }
     Thread.sleep(800)
     scenario.onActivity { val area=obstacles.viewport; obstacles.edit=area.copy(top=area.bottom-180f) }
     Thread.sleep(500)
     scenario.onActivity { frames.clear(); frames.add(playerTop()); obstacles.edit=null }
     Thread.sleep(500)
     scenario.onActivity {
      val first=frames.first(); val last=playerTop()
      assertTrue(last>first+100)
      assertTrue("Expected intermediate player positions",frames.distinct().count { it>first+1 && it<last-1 }>=2)
     }
     for(next in listOf(true,false)) {
      scenario.onActivity { horizontalFrames.clear(); horizontalFrames+=requireNotNull(travel.lastPosition).x; home.value=next }
      Thread.sleep(500)
      scenario.onActivity {
       val start=horizontalFrames.first()
       val end=requireNotNull(travel.lastPosition).x
       assertTrue("The two screen anchors must be distinct",kotlin.math.abs(start-end)>20f)
       assertTrue("The player should travel between the two screen anchors",
        horizontalFrames.distinct().count { it>minOf(start,end)+1 && it<maxOf(start,end)-1 }>=2)
      }
     }
     scenario.onActivity { incomingAtEnd.value=true }
     Thread.sleep(400)
     var topOfChat=androidx.compose.ui.geometry.Offset.Unspecified
     scenario.onActivity {
      assertTrue(playerTop() < obstacles.viewport.top+2f)
      topOfChat=requireNotNull(travel.lastPosition)
      settled.value=false
      home.value=true
     }
     Thread.sleep(200)
     scenario.onActivity {
      assertEquals(topOfChat,travel.lastPosition)
      assertTrue(playerTop() < obstacles.viewport.top+2f)
      horizontalFrames.clear()
      settled.value=true
     }
     Thread.sleep(400)
     scenario.onActivity {
      val homePosition=requireNotNull(travel.lastPosition)
      assertTrue(homePosition.x>topOfChat.x && homePosition.y>topOfChat.y)
      assertTrue(horizontalFrames.any { it>topOfChat.x+1f && it<homePosition.x-1f })
      settled.value=false
      home.value=false
     }
     Thread.sleep(200)
     scenario.onActivity { assertTrue(requireNotNull(travel.lastPosition).x>topOfChat.x); settled.value=true }
     Thread.sleep(400)
     scenario.onActivity { assertEquals(topOfChat,travel.lastPosition) }
     var beforeGroup=androidx.compose.ui.geometry.Offset.Unspecified
     scenario.onActivity {
      beforeGroup=requireNotNull(travel.lastPosition)
      settled.value=false
      home.value=true
      groupOpen.value=true
     }
     Thread.sleep(400)
     scenario.onActivity {
      assertTrue(travel.groupWindowOwnsPlayer)
      assertEquals(beforeGroup,travel.lastPosition)
      settled.value=true
     }
     Thread.sleep(150)
     scenario.onActivity {
      assertEquals(beforeGroup,travel.lastPosition)
      horizontalFrames.clear()
      groupOpen.value=false
     }
     Thread.sleep(400)
     scenario.onActivity {
      assertFalse(travel.groupWindowOwnsPlayer)
      val destination=requireNotNull(travel.lastPosition)
      assertTrue(destination.x>beforeGroup.x && destination.y>beforeGroup.y)
      assertTrue(horizontalFrames.any { it>beforeGroup.x+1f && it<destination.x-1f })
     }
    } finally { scenario.onActivity { app.submarine.ui.SharedAudio.close() } }
   }
  } finally { root.deleteRecursively() }
 }
 @Test fun cancelAndCountStayFixedWhenActionsScroll() {
  val actions=mutableListOf<androidx.compose.ui.layout.LayoutCoordinates>()
  val fixed=mutableListOf<androidx.compose.ui.layout.LayoutCoordinates>()
  val closed=mutableStateOf(false)
  ActivityScenario.launch(MainActivity::class.java).use { scenario ->
   scenario.onActivity { activity -> activity.setContent {
    Box(Modifier.statusBarsPadding().padding(top=32.dp).width(220.dp).onGloballyPositioned { fixed.clear(); fixed.add(it) }) {
     app.submarine.ui.SelectionHeaderExtension(2,20,7,{closed.value=true},{}) {
      repeat(7) { index ->
       Spacer(Modifier.size(48.dp).onGloballyPositioned { if(index==0) { actions.clear(); actions.add(it) } })
      }
     }
    }
   } }
   val automation=InstrumentationRegistry.getInstrumentation().uiAutomation
   fun cancel(node:AccessibilityNodeInfo?):AccessibilityNodeInfo? {
    if(node==null || node.contentDescription=="Отменить выделение") return node
    for(i in 0 until node.childCount) cancel(node.getChild(i))?.let { return it }
    return null
   }
   fun cancelBounds():Rect {
    if(android.os.Build.VERSION.SDK_INT>=33) automation.clearCache()
    return Rect().also { requireNotNull(cancel(automation.rootInActiveWindow)).getBoundsInScreen(it) }
   }
   Thread.sleep(800)
   val before=cancelBounds()
   var originalX=0f
   var left=0f
   scenario.onActivity { originalX=actions.single().positionInWindow().x; left=fixed.single().positionInWindow().x }
   val ins=InstrumentationRegistry.getInstrumentation()
   fun gesture(startX:Float,endX:Float) {
    val down=SystemClock.uptimeMillis()
    fun send(action:Int,x:Float) {
     val event=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,x,before.exactCenterY(),0)
     try { ins.sendPointerSync(event) } finally { event.recycle() }
    }
    send(MotionEvent.ACTION_DOWN,startX)
    if(startX!=endX) for(step in 1..12) {
     SystemClock.sleep(16)
     send(MotionEvent.ACTION_MOVE,startX+(endX-startX)*step/12)
    }
    send(MotionEvent.ACTION_UP,endX)
    ins.waitForIdleSync()
   }
   gesture(before.left-8f,left+8f)
   scenario.onActivity { assertTrue(actions.single().positionInWindow().x<originalX) }
   assertEquals(before,cancelBounds())
   gesture(before.exactCenterX(),before.exactCenterX())
   scenario.onActivity { assertTrue(closed.value) }
  }
 }
 @Test fun lateMediaResizeKeepsFooterVisibleUntilUserLeavesTail() {
  val height=mutableStateOf(80)
  val following=mutableStateOf(true)
  var followStarted=false
  lateinit var list:androidx.compose.foundation.lazy.LazyListState
  ActivityScenario.launch(MainActivity::class.java).use { scenario ->
   scenario.onActivity { activity -> activity.setContent {
    list=androidx.compose.foundation.lazy.rememberLazyListState()
    val animatedHeight=androidx.compose.animation.core.animateDpAsState(height.value.dp,
     androidx.compose.animation.core.tween(220),label="Album reaction height")
    androidx.compose.foundation.lazy.LazyColumn(Modifier.height(220.dp),state=list) {
     items(10) { Spacer(Modifier.height(40.dp)) }
     item { Spacer(Modifier.height(animatedHeight.value)) }
     item { androidx.compose.material3.Text("12:34 · прочитано") }
    }
    androidx.compose.runtime.LaunchedEffect(list) {
     list.scrollToItem(11)
     followStarted=true
     list.followGrowingTail(11) { following.value }
    }
    androidx.compose.runtime.LaunchedEffect(list) {
     androidx.compose.runtime.snapshotFlow { list.isScrollInProgress to list.canScrollForward }.collect { (scrolling,canForward) ->
      if(followStarted && scrolling) following.value=!canForward
     }
    }
   } }
   Thread.sleep(800)
   scenario.onActivity { height.value=200 }
   Thread.sleep(450)
   scenario.onActivity { assertTrue(following.value); assertFalse(list.canScrollForward); following.value=false; height.value=400 }
   Thread.sleep(450)
   scenario.onActivity { assertTrue(list.canScrollForward) }
  }
 }
 @Test fun selectingDoesNotMoveMessages() = runBlocking<Unit> {
  val ins = InstrumentationRegistry.getInstrumentation(); val app = ins.targetContext
  val root = File(app.cacheDir,"selection-fixture-${newId()}").apply { mkdirs() }
  val ctx = object: ContextWrapper(app) { override fun getFilesDir() = root }
  fun find(node: AccessibilityNodeInfo?,text: String): AccessibilityNodeInfo? {
   if(node == null) return null
   if(node.text?.toString() == text || node.contentDescription?.toString() == text) return node
   for(i in 0 until node.childCount) find(node.getChild(i),text)?.let { return it }; return null
  }
  fun bounds(text: String): Rect {
   if(android.os.Build.VERSION.SDK_INT >= 33) ins.uiAutomation.clearCache()
   for(i in 0..30) { find(ins.uiAutomation.rootInActiveWindow,text)?.let { return Rect().also(it::getBoundsInScreen) }; Thread.sleep(100) }
   error("Missing fixture text")
  }
  try {
   val repo = Repository(ctx); repo.load()
   val messages = (0..18).map { val e = Event(chatId = "peer",origin = repo.identity.id,timestamp=1000L+it,text = "Selection fixture $it"); Message(e,e.text,false,false,true,false) }
   val visibleMessages=mutableStateOf(messages)
   val editing=mutableStateOf(false)
   val files=mutableStateOf(emptyList<Attachment>())
   val obstacles=PlayerObstacles()
   val preparing=mutableStateOf(false)
   val chatOpen=mutableStateOf(true)
   var widthsAtOpen=listOf<Int?>()
   val selected = mutableStateOf<Set<String>>(emptySet())
   ActivityScenario.launch(MainActivity::class.java).use { scenario ->
    scenario.onActivity { activity -> activity.setContent { MaterialTheme {
     if(chatOpen.value) CompositionLocalProvider(LocalPlayerObstacles provides obstacles) {
      val settings=repo.state.collectAsState().value
      val measurements=rememberChatMeasurements(repo.identity.id,"peer",settings.deliveryMode,settings.showEachMessageTime)
      androidx.compose.runtime.DisposableEffect(Unit) {
       widthsAtOpen=visibleMessages.value.takeLast(2).map { measurements.natural[it.base.id] }
       onDispose {}
      }
      ChatScreen(repo,"peer",null,visibleMessages.value,null,"",{},"",editing.value,files.value,false,back = {},cancel = {},attach = {},send = {},call = {},exportHistory = {},clearHistory = {},replySelection = {},forwardSelection = {},selected = selected.value,toggle = {},clearSelection = {},deleteSelection = {},editSelection = {},menu = {},open = {},save = {},info = {},preparing=preparing.value,clearAttachments={files.value=emptyList()}) }
    } } }
    Thread.sleep(1500)
    repo.moveShortcut(ChatShortcut.ATTACH,-1)
    repo.moveShortcut(ChatShortcut.ATTACH,-1)
    repo.setAttachmentShortcut(true)
    val restored=Repository(ctx).also { it.load() }.state.value
    assertEquals(listOf(ChatShortcut.CALL,ChatShortcut.VIDEO,ChatShortcut.ATTACH,ChatShortcut.PIN,ChatShortcut.FAVORITES),orderedShortcuts(restored.shortcutOrder))
    assertTrue(restored.attachmentShortcut)
    bounds("Прикрепить файл")
    assertNull(find(ins.uiAutomation.rootInActiveWindow,"Прикрепить фото, GIF или файл"))
    repo.setAttachmentShortcut(false)
    bounds("Прикрепить фото, GIF или файл")
    assertNull(find(ins.uiAutomation.rootInActiveWindow,"Прикрепить файл"))
    val before = bounds("Selection fixture 18")
    scenario.onActivity { selected.value = setOf(messages.last().base.id) }
    Thread.sleep(700)
    assertEquals("Selection must preserve message position and width",before,bounds("Selection fixture 18"))
    assertNotNull(find(ins.uiAutomation.rootInActiveWindow,"Переслать"))
    val closeButton = bounds("Отменить выделение")
    val singleDelete = bounds("Удалить")
    val singleForward = bounds("Переслать")
    assertTrue(closeButton.bottom <= before.top)
    scenario.onActivity { selected.value = messages.takeLast(2).map { it.base.id }.toSet() }
    Thread.sleep(600)
    ins.uiAutomation.waitForIdle(250,5000)
    for(attempt in 0..30) {
     if(android.os.Build.VERSION.SDK_INT >= 33) ins.uiAutomation.clearCache()
     if(find(ins.uiAutomation.rootInActiveWindow,"Ответить")==null) break
     Thread.sleep(100)
    }
    assertEquals(closeButton.centerY(),bounds("Отменить выделение").centerY())
    assertNull(find(ins.uiAutomation.rootInActiveWindow,"Ответить"))
    val multiDelete=bounds("Удалить")
    assertTrue("Delete follows forward",multiDelete.left>=bounds("Переслать").right)
    assertTrue("Compact actions should move right",bounds("Переслать").centerX()>singleForward.centerX())
    assertEquals(before,bounds("Selection fixture 18"))
    scenario.onActivity { selected.value = messages.takeLast(12).map { it.base.id }.toSet() }
    Thread.sleep(600)
    assertEquals(multiDelete,bounds("Удалить"))
    assertEquals(closeButton.centerY(),bounds("Отменить выделение").centerY())
    scenario.onActivity { selected.value = setOf(messages.last().base.id) }
    Thread.sleep(600)
    assertEquals(closeButton.centerY(),bounds("Отменить выделение").centerY())
    assertNotNull(find(ins.uiAutomation.rootInActiveWindow,"Ответить"))
    assertEquals(singleDelete,bounds("Удалить"))
    scenario.onActivity { selected.value = emptySet() }
    Thread.sleep(500)
    assertEquals(before,bounds("Selection fixture 18"))
    val originalGap=before.top-bounds("Selection fixture 17").bottom
    repo.mergeMinuteMessages(true)
    repo.showEachMessageTime(false)
    Thread.sleep(900)
    val compactGap=bounds("Selection fixture 18").top-bounds("Selection fixture 17").bottom
    assertTrue("Merged text should have a smaller gap",compactGap<originalGap)
    repo.showEachMessageTime(true)
    val short=messages.takeLast(2).mapIndexed { index,m -> m.copy(text=if(index==0) "да" else "ок",delivered=false) }
    scenario.onActivity { visibleMessages.value=short }
    Thread.sleep(500)
    val shortBounds=bounds("ок")
    for(next in listOf(short.last().copy(delivered=true),short.last().copy(read=true))) {
     scenario.onActivity { visibleMessages.value=listOf(short.first(),next) }
     Thread.sleep(450)
     assertEquals("Delivery text must preserve the merged bubble edge",shortBounds,bounds("ок"))
    }
    val previousSpacing=bounds("ок").top-bounds("да").bottom
    val original=short.last()
    val next=original.copy(base=original.base.copy(id=newId(),timestamp=original.base.timestamp+1),text="ну")
    scenario.onActivity { visibleMessages.value=visibleMessages.value+next }
    Thread.sleep(400)
    assertEquals("Appended message must share the existing seam",previousSpacing,bounds("ну").top-bounds("ок").bottom)
    scenario.onActivity { visibleMessages.value=listOf(short.first(),original.copy(edited=true),next) }
    Thread.sleep(500)
    assertTrue("An edit opens the seam above",bounds("ок").top-bounds("да").bottom>previousSpacing)
    assertTrue("An edit opens the seam below",bounds("ну").top-bounds("ок").bottom>previousSpacing)
    scenario.onActivity { visibleMessages.value=messages }
    Thread.sleep(650)
    val oldBottom=bounds("Selection fixture 18").bottom
    val tail=messages.last()
    val appended=tail.copy(base=tail.base.copy(id=newId(),timestamp=tail.base.timestamp+1),text="Selection fixture 19")
    scenario.onActivity { visibleMessages.value=messages+appended }
    Thread.sleep(650)
    assertTrue("Scroll should follow the expanding final bubble",kotlin.math.abs(bounds("Selection fixture 19").bottom-oldBottom)<=2)
    scenario.onActivity { editing.value=true }
    Thread.sleep(500)
    scenario.onActivity { assertTrue(obstacles.edit!!.center.y>obstacles.viewport.center.y) }
    scenario.onActivity { preparing.value=true }
    bounds("Подготовка")
    Thread.sleep(400)
    val loadingBounds=requireNotNull(obstacles.draft)
    scenario.onActivity { preparing.value=false; files.value=listOf("draft.txt","second.txt").map { Attachment(newId(),it,"text/plain",1,"") } }
    Thread.sleep(500)
    scenario.onActivity {
     assertTrue(obstacles.edit!!.center.y<obstacles.viewport.center.y)
     assertTrue(obstacles.draft!!.top>obstacles.edit!!.bottom)
     assertEquals(loadingBounds,obstacles.draft)
     val middle=it.window.decorView.width/2f
     assertEquals(middle,obstacles.edit!!.center.x,1f)
     assertEquals(middle,obstacles.draft!!.center.x,1f)
    }
    val center=requireNotNull(obstacles.draft).center
    for(action in listOf(android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_UP)) {
     val time=android.os.SystemClock.uptimeMillis()
     val event=android.view.MotionEvent.obtain(time,time,action,center.x,center.y,0)
     event.source=android.view.InputDevice.SOURCE_TOUCHSCREEN
     ins.uiAutomation.injectInputEvent(event,true); event.recycle()
    }
    bounds("Убрать все вложения")
    var clear=find(ins.uiAutomation.rootInActiveWindow,"Убрать все вложения")
    while(clear!=null && !clear.isClickable) clear=clear.parent
    assertTrue(clear?.performAction(AccessibilityNodeInfo.ACTION_CLICK)==true)
    val dismissDeadline=android.os.SystemClock.uptimeMillis()+2500
    do {
     if(android.os.Build.VERSION.SDK_INT>=33) ins.uiAutomation.clearCache()
     assertNull("The sheet must retain its count while sliding away",find(ins.uiAutomation.rootInActiveWindow,"Вложения · 0"))
     var finished=false
     scenario.onActivity { finished=files.value.isEmpty() && obstacles.draft==null }
     if(finished) break
     Thread.sleep(32)
    } while(android.os.SystemClock.uptimeMillis()<dismissDeadline)
    scenario.onActivity { assertTrue(files.value.isEmpty()); assertTrue(editing.value); assertNull(obstacles.draft) }
    scenario.onActivity { editing.value=false; chatOpen.value=false }
    Thread.sleep(250)
    scenario.onActivity { chatOpen.value=true }
    Thread.sleep(400)
    scenario.onActivity { assertTrue("Reopening must start with measured widths: $widthsAtOpen",widthsAtOpen.size==2 && widthsAtOpen.all { it!=null && it>0 }) }


   }
  } finally { check(root.canonicalFile.parentFile == app.cacheDir.canonicalFile); root.deleteRecursively() }
 }
}
