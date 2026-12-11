package app.submarine.ui

import androidx.compose.runtime.mutableStateOf
import app.submarine.core.Attachment
import app.submarine.core.GroupLine
import app.submarine.core.Message
import app.submarine.core.ReplyReference
import app.submarine.core.radiogramPreview

internal class ChatComposeState {
    val reply=mutableStateOf<ReplyReference?>(null)
    val edit=mutableStateOf<Message?>(null)
    val editText=mutableStateOf("")
    val files=mutableStateOf(emptyList<Attachment>())
    val editFiles=mutableStateOf(emptyList<Attachment>())

    fun cancelEdit() {
        edit.value=null
        editText.value=""
        editFiles.value=emptyList()
    }

    fun startReply(message:Message) {
        cancelEdit()
        reply.value=ReplyReference(message.base.messageId,message.base.origin,radiogramPreview(message.text).take(500),message.base.attachment?.name.orEmpty())
    }

    fun startEdit(message:Message) {
        reply.value=null
        editText.value=message.text
        editFiles.value=listOfNotNull(message.base.attachment)
        edit.value=message
    }
}

internal class GroupComposeState {
    val reply=mutableStateOf<GroupLine?>(null)
    val edit=mutableStateOf<GroupLine?>(null)
    val editText=mutableStateOf("")
    val files=mutableStateOf(emptyList<Attachment>())

    fun startEdit(line:GroupLine) {
        editText.value=line.text
        edit.value=line
    }

    fun cancelEdit() {
        edit.value=null
        editText.value=""
    }
}
