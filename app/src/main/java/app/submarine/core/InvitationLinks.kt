package app.submarine.core

import kotlinx.serialization.encodeToString
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

internal const val INVITATION_LINK_PREFIX="submarine://invite/"
internal const val MAX_INVITATION_LINK_LENGTH=10_000
private const val COMPACT_INVITATION_PREFIX="${INVITATION_LINK_PREFIX}z/"
private const val MAX_INVITATION_BYTES=MAX_INVITATION_LINK_LENGTH*3/4
private val invitationEncoder=Base64.getUrlEncoder().withoutPadding()
private val invitationDecoder=Base64.getUrlDecoder()

internal fun encodeInvitationLink(invitation:Invitation):String =
    INVITATION_LINK_PREFIX+invitationEncoder.encodeToString(codec.encodeToString(invitation).encodeToByteArray())

internal fun compactInvitationLink(link:String):String {
    val json=invitationBytes(link)
    val compressed=ByteArrayOutputStream()
    DeflaterOutputStream(compressed).use { it.write(json) }
    return COMPACT_INVITATION_PREFIX+invitationEncoder.encodeToString(compressed.toByteArray())
}

internal fun decodeInvitationLink(link:String):Invitation =
    codec.decodeFromString<Invitation>(invitationBytes(link).decodeToString())

private fun invitationBytes(link:String):ByteArray {
    require(link.startsWith(INVITATION_LINK_PREFIX) && link.length<MAX_INVITATION_LINK_LENGTH) {
        "Нужна ссылка-приглашение Submarine"
    }
    if(!link.startsWith(COMPACT_INVITATION_PREFIX)) {
        return invitationDecoder.decode(link.removePrefix(INVITATION_LINK_PREFIX))
    }
    val compressed=invitationDecoder.decode(link.removePrefix(COMPACT_INVITATION_PREFIX))
    return InflaterInputStream(compressed.inputStream()).use { input ->
        val output=ByteArrayOutputStream()
        val buffer=ByteArray(1024)
        while(true) {
            val read=input.read(buffer)
            if(read<0) break
            require(output.size()+read<=MAX_INVITATION_BYTES) { "Ссылка-приглашение слишком большая" }
            output.write(buffer,0,read)
        }
        output.toByteArray()
    }
}
