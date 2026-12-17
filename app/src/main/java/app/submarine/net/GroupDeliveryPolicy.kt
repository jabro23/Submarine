package app.submarine.net

import app.submarine.core.Event
import app.submarine.core.SubGroup
import app.submarine.core.VaultState
import app.submarine.core.validId

private const val GROUP_DIRECT_ATTEMPT_MS=30_000L
internal const val GROUP_DIRECT_HEAD_START_MS=3_000L
internal const val GROUP_DISK_READY_PREFIX="group-disk-ready:"

internal fun groupDirectAttemptIsFresh(event:Event,now:Long):Boolean =
    event.isDirectGroupTraffic() && now-event.timestamp in 0 until GROUP_DIRECT_ATTEMPT_MS

internal fun waitForDirectGroupReceipt(event:Event,now:Long,activeRoute:Boolean):Boolean =
    activeRoute && event.isDirectGroupTraffic() && now-event.timestamp in 0 until GROUP_DIRECT_HEAD_START_MS

internal fun SubGroup.canShareFeed(self:String,peer:String):Boolean =
    !closed && !invited && self in members && peer in members && peer in sharedFeedPeers &&
        (members.size>=SHARED_GROUP_MIN_SIZE || members.size>=3 && peer in hybridFeedPeers)

internal fun VaultState.canNotifyGroupDisk(self:String,peer:String,group:String):Boolean =
    validId(group) && groups.any { it.id==group && !it.closed && !it.invited &&
        self in it.members && peer in it.members && peer in it.hybridFeedPeers }
