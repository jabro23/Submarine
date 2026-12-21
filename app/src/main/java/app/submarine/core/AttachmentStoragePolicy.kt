package app.submarine.core

import kotlinx.serialization.Serializable

internal const val STORAGE_MIB=1024L*1024
internal const val STORAGE_DAY_MS=24L*60*60*1000
internal const val STORAGE_GRACE_DAYS=7
internal val attachmentUnusedDays=listOf(7,14,30,60,90,0)
internal val attachmentSpaceOptions=listOf(0,128,256,512,1024,2048,4096,8192)

@Serializable
data class AttachmentStoragePolicy(
    val autoCleanUnused:Boolean=true,
    val unusedDays:Int=90,
    val phoneLimitMiB:Int=0,
    val phoneMinimumMiB:Int=256,
    val diskLimitMiB:Int=0,
    val diskMinimumMiB:Int=256,
    val emergencyEnabled:Boolean=true,
    val preserveGifCache:Boolean=true,
    val archiveAfterHours:Int=168
) {
    internal fun phonePressure(used:Long,free:Long)=
        storagePressure(used,free,phoneLimitMiB,phoneMinimumMiB)

    internal fun diskPressure(used:Long,free:Long)=
        storagePressure(used,free,diskLimitMiB,diskMinimumMiB)

    internal fun unusedEligible(since:Long,now:Long,pressure:Boolean):Boolean {
        if(since<=0 || now<since) return false
        val age=now-since
        return (unusedDays>0 && age>=unusedDays*STORAGE_DAY_MS) ||
            (pressure && age>=STORAGE_GRACE_DAYS*STORAGE_DAY_MS)
    }

    internal fun incomingFits(free:Long,size:Long)=free>=size+STORAGE_MIB
}

internal fun storagePressure(used:Long,free:Long,limitMiB:Int,minimumMiB:Int):Boolean =
    (limitMiB>0 && used>limitMiB*STORAGE_MIB) ||
        (minimumMiB>0 && free<minimumMiB*STORAGE_MIB)
