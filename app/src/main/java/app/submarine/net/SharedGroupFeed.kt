package app.submarine.net

import app.submarine.core.Event
import app.submarine.core.GROUP_SIZE_LIMIT
import app.submarine.core.GroupWire
import app.submarine.core.Kind
import app.submarine.core.Packet
import app.submarine.core.Peer
import app.submarine.core.codec
import app.submarine.core.validId
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.Serializable

internal const val SHARED_GROUP_FEED="shared-feed-v1"
internal const val SHARED_GROUP_MIN_SIZE=10
internal const val HYBRID_GROUP_FEED_VERSION=1L
internal const val SHARED_GROUP_MAX_BYTES=512*1024

@Serializable internal data class SharedGroupPost(val body:String,val tickets:Map<String,String>)
@Serializable private data class SharedGroupBody(val text:String,val name:String,val status:String)
@Serializable private data class SharedGroupTicket(
    val event:String,val message:String,val timestamp:Long,val key:GroupBlobKey,val bodyHash:String
)

internal object SharedGroupFeed {
    private val encoder=Base64.getEncoder()
    private val decoder=Base64.getDecoder()

    fun publish(crypto:CloudCrypto,lineId:String,name:String,status:String,recipients:Map<Peer,Event>):SharedGroupPost {
        require(validId(lineId) && recipients.size in 2..GROUP_SIZE_LIMIT)
        val first=recipients.values.first()
        val key=GroupBlobKey.create()
        val plain=codec.encodeToString(SharedGroupBody.serializer(),SharedGroupBody(first.text,name,status)).encodeToByteArray()
        val encrypted=crypt(Cipher.ENCRYPT_MODE,key,first.origin,lineId,plain)
        val hash=digest(encrypted)
        val tickets=recipients.map { (peer,event) ->
            require(event.text==first.text && event.origin==first.origin && event.chatId==peer.id && event.attachment==null)
            val ticket=SharedGroupTicket(event.id,event.messageId,event.timestamp,key,hash)
            val bytes=codec.encodeToString(SharedGroupTicket.serializer(),ticket).encodeToByteArray()
            tag(lineId,peer.id) to encoder.encodeToString(crypto.encrypt(peer,bytes))
        }.toMap()
        return SharedGroupPost(encoder.encodeToString(encrypted),tickets)
    }

    fun open(crypto:CloudCrypto,peer:Peer,self:String,lineId:String,post:SharedGroupPost):Packet? {
        require(validId(lineId) && post.tickets.size in 2..GROUP_SIZE_LIMIT)
        val sealed=post.tickets[tag(lineId,self)] ?: return null
        val ticket=codec.decodeFromString(SharedGroupTicket.serializer(),crypto.decrypt(peer,decoder.decode(sealed)).decodeToString())
        require(validId(ticket.event) && validId(ticket.message) && ticket.timestamp>0)
        val encrypted=decoder.decode(post.body)
        require(digest(encrypted)==ticket.bodyHash)
        val contents=crypt(Cipher.DECRYPT_MODE,ticket.key,peer.id,lineId,encrypted)
        val body=codec.decodeFromString(SharedGroupBody.serializer(),contents.decodeToString())
        val wire=codec.decodeFromString(GroupWire.serializer(),body.text)
        val row=requireNotNull(wire.line)
        require(wire.op=="meshLine" && validId(wire.group) && row.id==lineId && row.author==peer.id && row.attachment==null)
        val event=Event(id=ticket.event,chatId=self,origin=peer.id,messageId=ticket.message,kind=Kind.GROUP,
            text=body.text,timestamp=ticket.timestamp)
        return Packet(name=body.name,status=body.status,event=event)
    }

    private fun tag(lineId:String,recipient:String)=digest("submarine-group-feed-ticket/v1\n$lineId\n$recipient".encodeToByteArray())

    private fun crypt(mode:Int,key:GroupBlobKey,author:String,lineId:String,bytes:ByteArray):ByteArray {
        val secret=decoder.decode(key.key)
        return try {
            val nonce=decoder.decode(key.nonce)
            require(secret.size==32 && nonce.size==12)
            Cipher.getInstance("AES/GCM/NoPadding").run {
                init(mode,SecretKeySpec(secret,"AES"),GCMParameterSpec(128,nonce))
                updateAAD("submarine-group-feed/v1\n$author\n$lineId".encodeToByteArray())
                doFinal(bytes)
            }
        } finally { secret.fill(0) }
    }
}
