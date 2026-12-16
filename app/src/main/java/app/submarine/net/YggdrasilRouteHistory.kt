package app.submarine.net

import kotlinx.serialization.Serializable

private const val ROUTE_HISTORY_AGE=48*60*60_000L
private const val ROUTE_SAMPLE_INTERVAL=10*60_000L

@Serializable
internal data class YggdrasilRouteSuccess(
    val contact:String,
    val destination:String,
    val confirmedAt:Long,
    val confirmations:Int
)

internal fun confirmedYggdrasilRoutes(
    history:List<YggdrasilRouteSuccess>,contacts:Set<String>,now:Long
)=history.filter {
    it.contact in contacts && isYggNode(it.destination) && now-it.confirmedAt in 0 until ROUTE_HISTORY_AGE
}.sortedWith(compareByDescending<YggdrasilRouteSuccess> { it.confirmations }.thenByDescending { it.confirmedAt })

internal fun rememberYggdrasilRoute(
    history:List<YggdrasilRouteSuccess>,contacts:Set<String>,contact:String,destination:String,now:Long
):List<YggdrasilRouteSuccess> {
    if(contact !in contacts || !isYggNode(destination)) return history
    val current=confirmedYggdrasilRoutes(history,contacts,now)
    val prior=current.firstOrNull { it.contact==contact && it.destination==destination }
    if(prior!=null && now-prior.confirmedAt<ROUTE_SAMPLE_INTERVAL) return history
    val updated=YggdrasilRouteSuccess(contact,destination,now,((prior?.confirmations ?: 0)+1).coerceAtMost(32))
    return confirmedYggdrasilRoutes(current.filterNot { it.contact==contact }+updated,contacts,now).take(32)
}
