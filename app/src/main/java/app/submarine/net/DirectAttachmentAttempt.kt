package app.submarine.net

internal enum class DirectAttachmentAttempt {
    UNAVAILABLE, BUSY, IN_PROGRESS, DELIVERED, FAILED;

    val defersCloud get()=this==BUSY || this==IN_PROGRESS || this==DELIVERED
}

internal suspend fun attemptDirectAttachment(
    preferred:suspend ()->DirectAttachmentAttempt,
    alternative:suspend ()->DirectAttachmentAttempt
):DirectAttachmentAttempt {
    val first=preferred()
    if(first==DirectAttachmentAttempt.DELIVERED || first==DirectAttachmentAttempt.IN_PROGRESS) return first
    val second=alternative()
    if(second.defersCloud) return second
    return if(first==DirectAttachmentAttempt.BUSY) first
        else if(first==DirectAttachmentAttempt.FAILED || second==DirectAttachmentAttempt.FAILED) DirectAttachmentAttempt.FAILED
        else DirectAttachmentAttempt.UNAVAILABLE
}
