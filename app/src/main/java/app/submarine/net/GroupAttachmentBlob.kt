package app.submarine.net

import app.submarine.core.Attachment
import app.submarine.core.MAX_ATTACHMENT
import app.submarine.core.validId
import kotlinx.serialization.Serializable
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Sent only inside the signed, encrypted packet addressed to a group member. */
@Serializable internal data class GroupBlobKey(val key:String,val nonce:String) {
    companion object {
        fun create():GroupBlobKey {
            val random=SecureRandom()
            val encoder=Base64.getEncoder()
            return GroupBlobKey(encoder.encodeToString(ByteArray(32).also(random::nextBytes)),
                encoder.encodeToString(ByteArray(12).also(random::nextBytes)))
        }
    }

    fun encrypt(group:String,line:String,author:String,file:Attachment,plain:ByteArray):ByteArray {
        require(plain.size==file.size && digest(plain)==file.sha256)
        return cipher(Cipher.ENCRYPT_MODE,group,line,author,file).doFinal(plain)
    }

    fun decrypt(group:String,line:String,author:String,file:Attachment,encrypted:ByteArray):ByteArray {
        require(encrypted.size==file.size+16)
        return cipher(Cipher.DECRYPT_MODE,group,line,author,file).doFinal(encrypted).also {
            require(it.size==file.size && digest(it)==file.sha256)
        }
    }

    private fun cipher(mode:Int,group:String,line:String,author:String,file:Attachment):Cipher {
        require(validId(group) && validId(line) && validId(file.id) && file.size in 1..MAX_ATTACHMENT)
        require(author.matches(Regex("[a-f0-9]{64}")) && file.sha256.matches(Regex("[a-f0-9]{64}")))
        require(key.length==44 && nonce.length==16)
        val decoder=Base64.getDecoder()
        val decoded=decoder.decode(key)
        try {
            require(decoded.size==32)
            val iv=decoder.decode(nonce)
            require(iv.size==12)
            return Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode,SecretKeySpec(decoded,"AES"),GCMParameterSpec(128,iv))
                updateAAD("submarine-group-file-v1\n$group\n$line\n$author\n${file.id}\n${file.sha256}\n${file.size}".encodeToByteArray())
            }
        } finally { decoded.fill(0) }
    }
}
