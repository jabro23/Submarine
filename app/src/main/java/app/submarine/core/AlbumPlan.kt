package app.submarine.core

/** Oriented width/height in hundredths. The same plan travels with every photo. */
internal data class AlbumPlan(val ratios:List<Int>,val position:Int) {
    fun encode():String="photo-v1:${ratios.joinToString(".")}:$position"

    companion object {
        fun parse(value:String):AlbumPlan? {
            if(value.length>64 || !value.startsWith("photo-v1:")) return null
            val parts=value.split(':')
            if(parts.size!=3) return null
            val ratios=parts[1].split('.').map { it.toIntOrNull() ?: return null }
            if(ratios.size !in 2..10 || ratios.any { it !in 30..300 }) return null
            val position=parts[2].toIntOrNull() ?: return null
            return if(position in ratios.indices) AlbumPlan(ratios,position) else null
        }
    }
}

// MESSAGE has no target author. Keep the existing strict Event schema for older clients.
internal fun Event.photoPlan():AlbumPlan? =
    if(kind==Kind.MESSAGE && albumId.isNotEmpty() && attachment.isAlbumPhoto()) AlbumPlan.parse(targetAuthor) else null

internal fun Event.timelineKey():String =
    if(photoPlan()!=null) "album:$origin:$albumId:$forwarded" else id

internal data class AlbumCancellation(val album:String,val position:Int) {
    fun encode()="cancel-photo:$album:$position"
    companion object {
        fun parse(value:String):AlbumCancellation? {
            if(!value.startsWith("cancel-photo:") || value.length>55) return null
            val parts=value.split(':')
            val position=parts.getOrNull(2)?.toIntOrNull() ?: return null
            if(parts.size!=3 || !validId(parts[1]) || position !in 0..9) return null
            return AlbumCancellation(parts[1],position)
        }
    }
}

internal fun AlbumPlan.without(cancelled:Set<Int>):String {
    if(cancelled.isEmpty()) return encode()
    val remaining=ratios.indices.filterNot { it in cancelled }
    if(remaining.size<2 || position !in remaining) return ""
    return AlbumPlan(remaining.map { ratios[it] },remaining.indexOf(position)).encode()
}

internal fun SubGroup.cancelPhoto(author:String,cancellation:AlbumCancellation):SubGroup {
    val key="$author:${cancellation.album}"
    val removed=cancelledPhotos[key].orEmpty()
    if(cancellation.position in removed) return this
    return copy(cancelledPhotos=cancelledPhotos+(key to (removed+cancellation.position)))
}

internal fun GroupLine.photoLayout(group:SubGroup):String {
    val part=album ?: return ""
    val plan=AlbumPlan.parse(part.layout) ?: return ""
    return plan.without(group.cancelledPhotos["$author:${part.id}"].orEmpty())
}

internal fun List<Message>.albumPlan():List<Int>? {
    val first=firstOrNull()?.base?.photoPlan() ?: return null
    val positions=hashSetOf<Int>()
    for(message in this) {
        val part=message.base.photoPlan() ?: return null
        if(part.ratios!=first.ratios || !positions.add(part.position) || message.deleted) return null
    }
    return first.ratios
}
