package app.submarine.core

import kotlinx.serialization.Serializable

private val variableName=Regex("[a-z][a-z0-9_]{0,23}")
private val decimal=Regex("-?[0-9]+(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")
private val tokenPattern=Regex("\\{\\{([a-z][a-z0-9_]{0,23})\\}\\}")
internal const val MACRO_PUBLICATION_PACKET="macro-values-v1"

internal fun validMacroVariable(value:String)=variableName.matches(value)
internal fun macroToken(variable:String)="{{${variable}}}"
internal fun String.macroNames():Set<String> = tokenPattern.findAll(this).map { it.groupValues[1] }.toSet()
internal fun validMacroNumber(value:String)=value.length<=32 && decimal.matches(value) && value.toDoubleOrNull()?.isFinite()==true
internal val ChatMacroSource.cacheKey get()="$file/$field"

@Serializable data class MacroValue(
    val number:String?=null,
    val updatedAt:Long=0,
    val checkedAt:Long=0,
    val staleAt:Long=0,
    val failed:Boolean=false
) {
    internal fun valid(now:Long)=
        checkedAt in 0..(now+300_000) && updatedAt in 0..checkedAt &&
            staleAt in 0..(checkedAt+90_000_000) && (number==null || validMacroNumber(number))
}

@Serializable data class MacroProfileTemplate(val text:String,val revision:Long)
@Serializable data class MacroScopeSnapshot(val owner:String,val group:String="",val values:Map<String,MacroValue>)
@Serializable data class MacroPublication(
    val profile:MacroProfileTemplate?=null,
    val scopes:List<MacroScopeSnapshot> = emptyList()
)

internal data class RenderedMacroText(val text:String,val names:Set<String>,val stale:Boolean,val unavailable:Boolean,val latestUpdate:Long)

internal fun String.renderMacros(values:Map<String,MacroValue>,now:Long=System.currentTimeMillis()):RenderedMacroText {
    val names=linkedSetOf<String>()
    var stale=false
    var unavailable=false
    var updated=0L
    val text=tokenPattern.replace(this) { match ->
        val name=match.groupValues[1]
        names.add(name)
        val value=values[name]
        if(value?.number==null) unavailable=true
        if(value?.number!=null && (value.failed || value.staleAt in 1..now)) stale=true
        updated=maxOf(updated,value?.updatedAt ?: 0L)
        value?.number ?: "—"
    }
    return RenderedMacroText(text,names,stale,unavailable,updated)
}

internal fun VaultState.localMacroValues():Map<String,MacroValue> =
    chatMacros.asSequence().filter { it.enabled }.mapNotNull { entry ->
        val name=entry.definition.variable ?: return@mapNotNull null
        val source=entry.definition.source ?: return@mapNotNull null
        val snapshot=macroSourceValues[source.cacheKey] ?: MacroValue(number=entry.number,failed=entry.number!=null)
        val staleAt=if(snapshot.updatedAt<=0) 0L else snapshot.updatedAt+
            if(source.refreshSeconds>0) minOf(source.refreshSeconds+60,86400)*1000L else 86_400_000L
        name to snapshot.copy(staleAt=staleAt)
    }.toMap()

internal fun VaultState.macroValuesFor(owner:String,self:String,group:String=""):Map<String,MacroValue> =
    if(owner==self) localMacroValues() else macroReceived["$group/$owner"].orEmpty()

internal fun VaultState.peerMacroStatus(peer:Peer,now:Long=System.currentTimeMillis()):RenderedMacroText =
    (macroProfiles[peer.id]?.text ?: peer.status)
        .renderMacros(macroReceived["/${peer.id}"].orEmpty(),now)

internal fun VaultState.snapshotMessage(template:String):String {
    val values=localMacroValues()
    if(values.isEmpty()) return template
    return tokenPattern.replace(template) { match ->
        val name=match.groupValues[1]
        if(name in values) values[name]?.number ?: "—" else match.value
    }
}

internal fun VaultState.groupStatus(group:SubGroup,self:String,now:Long=System.currentTimeMillis()):RenderedMacroText =
    group.status.renderMacros(macroValuesFor(group.admin,self,group.id),now)

private fun Set<String>.takeLastNames()=toList().takeLast(20).toSet()

internal fun VaultState.macroPublication(peer:String,self:String):MacroPublication? {
    val local=localMacroValues()
    val directNames=status.macroNames().takeLastNames()
    fun localScope(group:String,names:Set<String>)=MacroScopeSnapshot(self,group,names.associateWith {
        local[it]?.let { value -> value.copy(checkedAt=maxOf(value.checkedAt,macroDefinitionsChangedAt)) }
            ?: MacroValue(checkedAt=macroDefinitionsChangedAt,failed=true)
    })
    val scopes=buildList {
        if(directNames.isNotEmpty()) add(localScope("",directNames))
        for(group in groups) {
            if(group.closed || group.invited || group.admin!=self || peer !in group.members) continue
            val names=group.status.macroNames().takeLastNames()
            if(names.isNotEmpty()) add(localScope(group.id,names))
        }
    }.take(256)
    val profile=if(macroProfileRevision>0 || status.macroNames().isNotEmpty()) {
        MacroProfileTemplate(renderLegacyStatus(status).take(80),macroProfileRevision)
    } else null
    return MacroPublication(profile,scopes).takeIf { profile!=null || scopes.isNotEmpty() }
}

internal fun VaultState.acceptMacroPublication(peer:String,self:String,publication:MacroPublication,now:Long):VaultState {
    if(peer==self || peers.none { it.id==peer }) return this
    val profile=publication.profile?.takeIf {
        it.text.length<=80 && it.revision in 0..(now+300_000) &&
            (macroProfiles[peer]?.revision ?: -1)<it.revision
    }
    val samples=macroReceived.toMutableMap()
    for(scope in publication.scopes.take(256)) {
        if(scope.owner==self || scope.values.size>20) continue
        if(scope.group.isEmpty()) {
            if(scope.owner!=peer) continue
        } else {
            val group=groups.find { it.id==scope.group && !it.closed && !it.invited } ?: continue
            if(self !in group.members || peer !in group.members || scope.owner !in group.members) continue
            if(peer!=group.admin || scope.owner!=peer) continue
        }
        val key="${scope.group}/${scope.owner}"
        val current=samples[key].orEmpty().toMutableMap()
        for((name,value) in scope.values) {
            if(!validMacroVariable(name) || !value.valid(now)) continue
            if(value.checkedAt>(current[name]?.checkedAt ?: -1)) current[name]=value
        }
        if(current.isNotEmpty()) samples[key]=current.entries.sortedByDescending { it.value.checkedAt }
            .take(20).associate { it.toPair() }
    }
    val bounded=samples.entries.takeLastScopes()
    return copy(macroReceived=bounded,macroProfiles=if(profile==null) macroProfiles else macroProfiles+(peer to profile))
}

private fun Set<Map.Entry<String,Map<String,MacroValue>>>.takeLastScopes()=
    sortedByDescending { it.value.values.maxOf { value -> value.checkedAt } }.take(512).associate { it.toPair() }
