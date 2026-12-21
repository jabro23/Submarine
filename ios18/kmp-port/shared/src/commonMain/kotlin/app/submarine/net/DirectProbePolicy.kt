package app.submarine.net

// Extracted from Android 0.3.149 InternetMessages.kt; timestamps are monotonic.
private const val ACTIVE_PROBE_INTERVAL=5*60_000L
private const val IDLE_PROBE_INTERVAL=10*60_000L
private const val MAX_FAST_PROBE_RETRIES=5

internal fun directProbeInterval(active:Boolean,focusedRecovery:Boolean=false,failures:Int=0):Long =
    if(focusedRecovery && failures in 1..MAX_FAST_PROBE_RETRIES) (2_000L shl (failures-1)).coerceAtMost(30_000L)
    else if(active) ACTIVE_PROBE_INTERVAL else IDLE_PROBE_INTERVAL

internal fun directProbeDue(last:Long?,now:Long,active:Boolean,focusedRecovery:Boolean=false,failures:Int=0):Boolean =
    last==null || now-last>=directProbeInterval(active,focusedRecovery,failures)
