package app.submarine.data

import android.os.Process
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

internal val mediaPreviewWorker=Executors.newSingleThreadExecutor { task ->
    Thread({
        Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
        task.run()
    },"Submarine previews").apply { isDaemon=true }
}.asCoroutineDispatcher()

internal val cachedMediaWorker=Dispatchers.IO.limitedParallelism(2)

internal class MediaPreviewWork(initiallyIdle:Boolean=true) {
    val pendingVideoSizes=androidx.compose.runtime.mutableStateMapOf<Any,Unit>()
    var opening by androidx.compose.runtime.mutableStateOf(true)
    // A recycled row keeps its initial frame until the conversation is reopened.
    private val historyAspects=mutableMapOf<String,Float>()
    fun historyAspect(key:String,initial:Float):Float = historyAspects.getOrPut(key) { initial }

    private val mutableIdle=MutableStateFlow(initiallyIdle)
    val idle=mutableIdle.asStateFlow()

    fun setIdle(value:Boolean) { mutableIdle.value=value }

    suspend fun awaitIdle() { idle.first { it } }
}
