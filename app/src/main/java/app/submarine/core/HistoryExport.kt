package app.submarine.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun exportHistory(state: VaultState, chat: String, self: String): String = buildString {
    val peerName = state.peers.find { it.id == chat }?.displayName ?: "Сохранённое"
    appendLine("Submarine — $peerName")
    appendLine("Текстовая копия переписки. Вложения перечислены без содержимого.")
    appendLine()
    val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss",Locale.ROOT)
    for(entry in chatTimeline(messages(state,chat,self),state.callHistory,chat)) {
        entry.call?.let { call ->
            appendLine("[${format.format(Date(call.timestamp))}] ${callDescription(call)}")
            if(call.result.isNotBlank() && call.result != callDescription(call)) appendLine(call.result)
            appendLine()
        }
        for(message in entry.messages) {
        val event = message.base
        appendLine("[${format.format(Date(event.timestamp))}] ${if(event.origin == self) state.name else peerName}")
        if(message.deleted) appendLine("[Сообщение удалено]") else {
            if(event.forwarded) appendLine("[Переслано]")
            if(event.replyTo != null) appendLine("Ответ на: ${event.replyTo.excerpt.ifEmpty { event.replyTo.attachmentName }}")
            else if(event.quote.isNotEmpty()) appendLine("Ответ на: ${event.quote}")
            val radio=radiogramText(message.text)
            if(radio!=null) {
                appendLine("[Радиограмма]")
                appendLine(radio)
            } else if(message.text.isNotEmpty()) appendLine(message.text)
            event.attachment?.let { appendLine("[Вложение: ${it.name}, ${it.size} байт]") }
            if(message.edited) appendLine("[Изменено]")
        }
        appendLine()
        }
    }
}
