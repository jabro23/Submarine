package app.submarine.net

import app.submarine.core.ChatMacroSource
import app.submarine.core.MacroValue
import app.submarine.core.cacheKey

internal class MacroRefreshSchedule {
    private data class Attempt(val whenMillis:Long,val fields:Set<String>,val failed:Boolean)
    private val attempts=mutableMapOf<String,Attempt>()

    fun retain(files:Set<String>) { attempts.keys.retainAll(files) }

    fun record(file:String,fields:Set<String>,monotonicMillis:Long,failed:Boolean) {
        attempts[file]=Attempt(monotonicMillis,fields,failed)
    }

    fun due(file:String,sources:List<ChatMacroSource>,samples:Map<String,MacroValue>,wallMillis:Long,monotonicMillis:Long):Boolean {
        val active=sources.filter { it.refreshSeconds>0 }
        val interval=active.minOfOrNull { it.refreshSeconds }?.times(1000L) ?: return false
        val attempt=attempts[file]
        if(attempt!=null && sources.all { it.field in attempt.fields })
            return monotonicMillis-attempt.whenMillis>=if(attempt.failed) minOf(interval,60_000L) else interval
        return sources.any { source ->
            val sample=samples[source.cacheKey] ?: return@any true
            val elapsed=wallMillis-sample.checkedAt
            elapsed<0 || elapsed>=if(sample.failed) minOf(interval,60_000L) else interval
        }
    }
}
