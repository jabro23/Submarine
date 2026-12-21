package app.submarine.net

// Local names are kept private to avoid redeclaring the port's existing wire constants.
private val directPriorityFiles=listOf("direct-link.bin","capabilities-direct-proof.bin",
    "capabilities-direct-probe.bin","capabilities-yggdrasil.bin")
private val priorityControlFiles=directPriorityFiles.toSet()+setOf(
    "macro-values.bin","push-pair-request.bin","push-pair-reply.bin")

/** Equivalent to Android 0.3.149 prioritizedDiskReceiveBatch; input is already sorted. */
internal fun prioritizedDiskReceiveBatch(ordered:List<String>,limit:Int):List<String> {
    val calls=ordered.takeWhile { it.startsWith("call-") }
    val remaining=ordered.drop(calls.size)
    val firstText=remaining.firstOrNull()?.takeUnless {
        it in priorityControlFiles || it.startsWith("ack-") || it.startsWith("00000000-")
    }
    val directControls=remaining.filter { it in directPriorityFiles }
        .sortedBy { directPriorityFiles.indexOf(it) }.take(2)
    return (calls+listOfNotNull(firstText)+directControls+remaining).distinct().take(limit)
}
