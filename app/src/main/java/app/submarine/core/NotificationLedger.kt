package app.submarine.core

internal enum class NotificationPresentation { SKIP, SILENT, ALERT }

/** Tracks alerts across process restarts without changing the unread message state. */
internal class NotificationLedger(saved:String?,private val capacity:Int=4096) {
    private val known=LinkedHashSet(saved.orEmpty().lineSequence().filter { it.isNotEmpty() }.toList().takeLast(capacity))
    var changed=saved==null
        private set
    var migrating=saved==null
        private set

    fun presentation(keys:List<String>,active:Boolean,refresh:Boolean,headline:String?=null):NotificationPresentation = when {
        migrating && active -> NotificationPresentation.SILENT
        keys.all(known::contains) -> if(active) NotificationPresentation.SILENT else NotificationPresentation.SKIP
        refresh -> NotificationPresentation.SILENT
        headline!=null && headline in known -> NotificationPresentation.SILENT
        else -> NotificationPresentation.ALERT
    }

    fun record(keys:List<String>) {
        if(keys.all(known::contains)) return
        keys.forEach { known.remove(it); known.add(it) }
        while(known.size>capacity) known.remove(known.first())
        changed=true
    }

    fun migratePreviouslyReceived(keys:List<String>) {
        if(migrating) record(keys)
    }

    fun serialize():String = known.joinToString("\n")

    fun persisted() {
        changed=false
        migrating=false
    }
}
