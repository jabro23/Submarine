package app.submarine.ui

import android.util.LruCache
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import app.submarine.core.ChatTimelineEntry
import app.submarine.core.Event
import app.submarine.core.GroupPacketHistory
import app.submarine.core.Message
import app.submarine.core.MessagePages
import app.submarine.core.TimelinePages
import app.submarine.core.VaultState
import app.submarine.core.chatTimeline
import app.submarine.core.messages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.lang.ref.WeakReference

internal val LocalHistoryMediaReady=compositionLocalOf { true }
private val historyWorker=Dispatchers.Default.limitedParallelism(1)
private val contactsWorker=Dispatchers.Default.limitedParallelism(1)

/** Prepare group delivery metadata independently of opening the conversation. */
@Composable internal fun rememberGroupPacketHistory(events:List<Event>,self:String) = key(self) {
    produceState<GroupPacketHistory?>(null,events) {
        if(self.isEmpty()) return@produceState
        val previous=value ?: GroupPacketHistory(emptyList(),emptyMap())
        value=withContext(Dispatchers.Default) { previous.update(events,self) }
    }
}

internal data class ContactHistorySummary(val last:Message?,val unread:Int)
internal data class PreparedChatHistory(val messages:List<Message>,val timeline:List<ChatTimelineEntry>) {
    val keys=(timeline as? TimelinePages)?.keys ?: timeline.map { it.key }
    val messageIds by lazy {
        (messages as? MessagePages)?.bases?.mapTo(hashSetOf()) { it.id } ?: messages.mapTo(hashSetOf()) { it.base.id }
    }
    init {
        if(messages is MessagePages) {
            messageIds
            timeline.lastOrNull()
        }
    }
}

internal class RecentChatHistories {
    private data class Entry(val input:List<WeakReference<Any>>,val history:PreparedChatHistory)
    private class EventIndex(val source:List<Event>,val byChat:Map<String,List<Event>>)
    @Volatile private var eventIndex:EventIndex?=null

    fun eventsByChat(events:List<Event>):Map<String,List<Event>> =
        eventIndex?.takeIf { it.source===events }?.byChat
            ?: events.groupBy { it.chatId }.also { eventIndex=EventIndex(events,it) }
    private val entries=object:LruCache<String,Entry>(3200) {
        override fun sizeOf(key:String,value:Entry)=value.history.messages.size.coerceAtLeast(64)
    }

    private fun sources(state:VaultState)=listOf(state.events,state.hiddenMessages,state.delivered,state.localTimelineTimes,state.callHistory)

    fun get(chat:String,state:VaultState):PreparedChatHistory? {
        val entry=entries.get(chat) ?: return null
        val current=sources(state)
        return entry.history.takeIf { entry.input.indices.all { entry.input[it].get()===current[it] } }
    }

    fun put(chat:String,state:VaultState,history:PreparedChatHistory) {
        entries.put(chat,Entry(sources(state).map { WeakReference<Any>(it) },history))
    }
}

@Composable internal fun rememberContactHistorySummaries(state:VaultState,self:String,ready:Boolean,recent:RecentChatHistories) =
    key(self) {
        produceState<Map<String,ContactHistorySummary>?>(null,ready,state.events,state.hiddenMessages,
            state.localTimelineTimes,state.seen) {
            if(!ready) return@produceState
            value=withContext(contactsWorker) {
                val byChat=recent.eventsByChat(state.events)
                val likelyNext=byChat.entries.sortedByDescending { it.value.lastOrNull()?.timestamp }.take(3).map { it.key }.toSet()
                byChat.mapValues { (id,events) ->
                    ensureActive()
                    val prepared=recent.get(id,state)
                    val history=prepared?.messages ?: messages(state,id,self,events)
                    if(prepared==null && id in likelyNext && history.size<=3200) {
                        recent.put(id,state,PreparedChatHistory(history,chatTimeline(history,state.callHistory,id)))
                    }
                    ContactHistorySummary(history.lastOrNull(),if(history is MessagePages) history.indices.count { history.unread(it,id,state.seen) } else history.count {
                        it.base.origin==id && !it.deleted && it.base.id !in state.seen
                    })
                }
            }
        }
    }

@Composable internal fun rememberPreparedChatHistory(state:VaultState,chat:String,self:String,recent:RecentChatHistories) =
    key(chat,self) {
        val initial=remember(recent) { recent.get(chat,state) }
        produceState(initial,state.events,state.hiddenMessages,state.delivered,
            state.localTimelineTimes,state.callHistory) {
            value=recent.get(chat,state) ?: withContext(historyWorker) {
                val items=messages(state,chat,self,recent.eventsByChat(state.events)[chat].orEmpty())
                PreparedChatHistory(items,chatTimeline(items,state.callHistory,chat))
            }.also { recent.put(chat,state,it) }
        }.value
    }
