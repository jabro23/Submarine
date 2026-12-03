package app.submarine.core

fun albumPhotosForSaving(state: VaultState,selected: Message,self: String): List<Message> {
    fun isPhoto(message: Message) = !message.deleted && message.base.attachment.isAlbumPhoto()
    if(!isPhoto(selected) || selected.base.albumId.isEmpty()) return emptyList()
    state.groups.firstOrNull { it.id==selected.base.chatId }?.let { group ->
        val selectedLine=group.lines.firstOrNull { it.id==selected.base.id } ?: return emptyList()
        return group.lines.filter { it.author==selectedLine.author && it.album?.id==selected.base.albumId && it.id !in group.hiddenLines }
            .sortedBy { it.album?.position }.map { it.asMessage(group) }.filter(::isPhoto)
    }
    return messages(state,selected.base.chatId,self).filter {
        it.base.albumId == selected.base.albumId && it.base.origin == selected.base.origin && isPhoto(it)
    }
}
