package app.submarine.net

// The caller must invalidate only evidence older than the failed attempt.
internal fun yggRouteRetryDelay(attempt:Int,hadActiveRoute:Boolean,focused:Boolean,waitForRoute:Boolean):Long =
    when {
        hadActiveRoute -> 2_000L
        focused || waitForRoute -> (2_000L shl (attempt.coerceIn(1,5)-1)).coerceAtMost(30_000L)
        else -> 60_000L
    }

// Both timestamps here are wall-clock message times, not monotonic session times.
internal fun yggRecentFocusedActivity(now:Long,latest:Long):Boolean =
    now-latest in -60_000L..120_000L
