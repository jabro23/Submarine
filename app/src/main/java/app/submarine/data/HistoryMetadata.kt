package app.submarine.data

import app.submarine.core.VaultState
import app.submarine.core.codec
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.security.MessageDigest

/**
 * Keep a single valid legacy JSON document. Align growing collections on part
 * boundaries, before the small fields (including eventCount) that change often.
 * Hashes live only in memory and are published after the SQLite commit.
 */
internal class HistoryMetadata {
    private data class Section(val source:Any, val start:Int, val end:Int)
    private val sections=mutableMapOf<String,Section>()
    private val hashes=mutableListOf<ByteArray>()
    val size get()=hashes.size

    fun recordStoredPart(bytes:ByteArray) {
        hashes+=MessageDigest.getInstance("SHA-256").digest(bytes)
    }

    fun encode(state:VaultState, compact:JsonObject, previous:HistoryMetadata?, limit:Int,
               write:(Int,ByteArray)->Unit) {
        val digest=MessageDigest.getInstance("SHA-256")
        fun emit(bytes:ByteArray) {
            for(offset in bytes.indices step limit) {
                val part=hashes.size
                val chunk=if(bytes.size<=limit) bytes else bytes.copyOfRange(offset,minOf(bytes.size,offset+limit))
                val hash=digest.digest(chunk)
                if(previous?.hashes?.getOrNull(part)?.contentEquals(hash)!=true) write(part,chunk)
                hashes+=hash
            }
        }
        fun section(name:String, source:Any, encode:()->String) {
            val start=hashes.size
            val old=previous?.sections?.get(name)
            if(old!=null && old.start==start && old.source===source) {
                hashes.addAll(previous.hashes.subList(start,old.end))
            } else emit(encode().encodeToByteArray())
            sections[name]=Section(source,start,hashes.size)
        }
        section("delivered",state.delivered) { "{\"state\":{\"delivered\":"+codec.encodeToString(state.delivered) }
        section("seen",state.seen) { ",\"seen\":"+codec.encodeToString(state.seen) }
        section("routes",state.messageRoutes) { ",\"messageRoutes\":"+codec.encodeToString(state.messageRoutes) }
        section("times",state.localTimelineTimes) { ",\"localTimelineTimes\":"+codec.encodeToString(state.localTimelineTimes) }
        val fields=compact.getValue("state").jsonObject - setOf("delivered","seen","messageRoutes","localTimelineTimes")
        val rest=compact-"state"
        check(fields.isNotEmpty() && rest.isNotEmpty())
        emit((","+JsonObject(fields).toString().drop(1)+","+JsonObject(rest).toString().drop(1)).encodeToByteArray())
    }
}
