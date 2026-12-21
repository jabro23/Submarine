package app.submarine.net

/** Keep accepting receipts after the live send slot has been handed back to Disk. */
internal class DirectReceiptWindow {
    private val expiry=linkedMapOf<String,Long>()

    fun record(id:String,now:Long) {
        expiry.remove(id)
        expiry[id]=now+300_000L
        if(expiry.size>1024) expiry.remove(expiry.keys.first())
    }

    fun accepts(id:String,now:Long):Boolean = (expiry[id] ?: Long.MIN_VALUE)>now

    fun expire(now:Long) { expiry.entries.removeAll { it.value<=now } }

    fun remove(id:String) { expiry.remove(id) }
}
