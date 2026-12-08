package app.submarine.net

internal data class ConnectionUptime(val startedAt:Long?=null,val interruptedAt:Long?=null) {
    fun observe(access:ServiceAccess,now:Long):ConnectionUptime = when(access) {
        ServiceAccess.CHECKING -> this
        ServiceAccess.UNREACHABLE -> if(startedAt==null || interruptedAt!=null) this else copy(interruptedAt=now)
        ServiceAccess.GOOGLE,ServiceAccess.DISK_ONLY ->
            ConnectionUptime(if(elapsed(now)==null) now else startedAt)
    }

    fun elapsed(now:Long):Long? =
        startedAt?.takeUnless { interruptedAt!=null && now-interruptedAt>=10_000L }
            ?.let { (now-it).coerceAtLeast(0L) }

    fun bezelElapsed(now:Long,resetAt:Long?):Long? {
        val total=elapsed(now) ?: return null
        val start=startedAt ?: return null
        return resetAt?.takeIf { it>=start }?.let { (now-it).coerceAtLeast(0L) } ?: total
    }
}
