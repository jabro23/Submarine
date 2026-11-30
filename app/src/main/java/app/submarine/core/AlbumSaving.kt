package app.submarine.core

fun albumPhotosForSaving(state: VaultState,selected: Message,self: String): List<Message> {
    fun isPhoto(message: Message) = !message.deleted && message.base.attachment?.let {
        it.mime.startsWith("image/") && it.mime != "image/gif"
    } == true
    if(!isPhoto(selected) || selected.base.albumId.isEmpty()) return emptyList()
    return messages(state,selected.base.chatId,self).filter {
        it.base.albumId == selected.base.albumId && it.base.origin == selected.base.origin && isPhoto(it)
    }
}
