package app.submarine.net

import android.content.Context
import android.util.Base64
import app.submarine.core.*
import app.submarine.data.EncryptedFiles
import com.google.crypto.tink.*
import com.google.crypto.tink.hybrid.HybridConfig
import java.io.*
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import kotlinx.serialization.encodeToString

class CloudCrypto(context: Context,private val identity: Identity) {
    companion object { private val lock = Any() }
    private val files = EncryptedFiles(context)
    private val handle: KeysetHandle = synchronized(lock) {
        HybridConfig.register()
        if(!files.exists("cloud-key-v1")) {
            val generated = KeysetHandle.generateNew(KeyTemplates.get("DHKEM_X25519_HKDF_SHA256_HKDF_SHA256_AES_256_GCM"))
            val output = ByteArrayOutputStream(); CleartextKeysetHandle.write(generated,BinaryKeysetWriter.withOutputStream(output))
            files.write("cloud-key-v1",output.toByteArray())
        }
        CleartextKeysetHandle.read(BinaryKeysetReader.withBytes(files.read("cloud-key-v1")))
    }
    fun publicKey(): String { val output = ByteArrayOutputStream(); handle.publicKeysetHandle.writeNoSecret(BinaryKeysetWriter.withOutputStream(output)); return b64(output.toByteArray()) }
    fun invitation(name: String,url: String,postQuantum: Boolean = false) =
        Invitation(version = if(postQuantum) 3 else 2,fingerprint = identity.id,name = name,hosts = emptyList(),diskUrl = url,
            signingKey = b64(identity.publicKeyBytes),encryptionKey = if(postQuantum) b64(PostQuantumCloud.publicKey(files)) else publicKey())
            .let { it.copy(signature = b64(identity.sign(invitationBytes(it)))) }
    fun encrypt(peer: Peer,plain: ByteArray): ByteArray = encrypt(peer,plain,null)

    private fun historyPeer(encryptionKey:String="")=Peer(identity.id,"","",signingKey=b64(identity.publicKeyBytes),encryptionKey=encryptionKey)
    internal fun encryptHistory(name:String,plain:ByteArray,contact:Peer?=null):ByteArray {
        val contactKey=contact?.encryptionKey?.takeIf(String::isNotEmpty)
        val xWing=files.exists(PostQuantumCloud.PRIVATE_KEY_FILE) ||
            contactKey?.let { PostQuantumCloud.importPublic(unb64(it))!=null }==true
        val public=if(xWing) b64(PostQuantumCloud.publicKey(files)) else publicKey()
        return encrypt(historyPeer(public),plain,name)
    }
    internal fun decryptHistory(name:String,envelope:ByteArray)=decrypt(historyPeer(),envelope,name)

    private fun encrypt(peer:Peer,plain:ByteArray,historyName:String?):ByteArray {
        require(peer.encryptionKey.isNotEmpty() && plain.size <= MAX_FRAME)
        val public=unb64(peer.encryptionKey)
        val pq=PostQuantumCloud.importPublic(public)
        val context = binding(identity.id,peer.id,pq!=null,historyName)
        val ciphertext = if(pq!=null) PostQuantumCloud.encrypt(pq,plain,context)
            else KeysetHandle.readNoSecret(BinaryKeysetReader.withBytes(public)).getPrimitive(HybridEncrypt::class.java).encrypt(plain,context)
        val signature = identity.sign(context+ciphertext)
        return ByteArrayOutputStream().also { stream -> DataOutputStream(stream).use {
            if(pq!=null) it.writeInt(PostQuantumCloud.ENVELOPE_MARKER)
            it.writeInt(signature.size); it.write(signature); it.write(ciphertext)
        } }.toByteArray()
    }
    fun decrypt(peer: Peer,envelope: ByteArray): ByteArray = decrypt(peer,envelope,null)

    private fun decrypt(peer:Peer,envelope:ByteArray,historyName:String?):ByteArray {
        require(envelope.size in 50..MAX_ENVELOPE)
        val input = DataInputStream(ByteArrayInputStream(envelope))
        val marker = input.readInt()
        val pq=marker==PostQuantumCloud.ENVELOPE_MARKER
        val size=if(pq) input.readInt() else marker
        require(size in 8..2048 && size<input.available())
        val signature = ByteArray(size); input.readFully(signature); val ciphertext = input.readBytes()
        val context = binding(peer.id,identity.id,pq,historyName)
        require(verify(peer.signingKey,peer.id,context+ciphertext,signature)) { "Подпись отправителя не подтверждена" }
        return (if(pq) PostQuantumCloud.decrypt(PostQuantumCloud.importPrivate(files.read(PostQuantumCloud.PRIVATE_KEY_FILE)),ciphertext,context)
            else handle.getPrimitive(HybridDecrypt::class.java).decrypt(ciphertext,context)).also { require(it.size <= MAX_FRAME) }
    }
}
private fun binding(sender:String,recipient:String,pq:Boolean,historyName:String?) =
    (if(historyName==null) "submarine-cloud-${if(pq) "xwing-v1" else "v1"}\n$sender\n$recipient"
    else "submarine-history-${if(pq) "xwing-v1" else "v1"}\n$sender\n$historyName").toByteArray()
private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes,Base64.NO_WRAP)
private fun unb64(value: String) = Base64.decode(value,Base64.NO_WRAP)
private fun invitationBytes(invitation: Invitation) = codec.encodeToString(invitation.copy(signature = "")).toByteArray()
private fun verify(key: String,fingerprint: String,bytes: ByteArray,signature: ByteArray): Boolean {
    val encoded = unb64(key); require(encoded.size <= 1024 && digest(encoded) == fingerprint)
    return verifyAccountSignature(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(encoded)),bytes,signature)
}
fun verifyCloudInvitation(invitation: Invitation): Boolean = runCatching {
    invitation.version in 2..3 && invitation.hosts.isEmpty() && validPublicDiskUrl(invitation.diskUrl) && invitation.encryptionKey.length in 1..4096 && invitation.signingKey.length in 1..2048 && invitation.signature.length in 1..3072 &&
        (invitation.version!=3 || PostQuantumCloud.importPublic(unb64(invitation.encryptionKey))!=null) &&
        verify(invitation.signingKey,invitation.fingerprint,invitationBytes(invitation),unb64(invitation.signature))
}.getOrDefault(false)

internal fun verifyInvitationIdentitySignature(invitation:Invitation,bytes:ByteArray,signature:String):Boolean =
    signature.length in 1..3072 && verifyCloudInvitation(invitation) &&
        verifyIdentitySignature(invitation.signingKey,invitation.fingerprint,bytes,signature)

internal fun verifyIdentitySignature(key:String,fingerprint:String,bytes:ByteArray,signature:String):Boolean =
    key.length in 1..2048 && signature.length in 1..3072 && runCatching {
        verify(key,fingerprint,bytes,unb64(signature))
    }.getOrDefault(false)

/**
 * Direct LAN invitations are authenticated as well. Version 1 remains the wire version for
 * compatibility with older clients; older clients ignore the extra signature and keep their
 * previous trust-on-first-use behavior.
 */
fun signedDirectInvitation(identity: Identity, name: String, hosts: List<String>, port: Int = DEFAULT_PORT,
    encryptionKey:String=""): Invitation {
    val value = Invitation(version = 1, fingerprint = identity.id, name = name, hosts = hosts, port = port,
        signingKey = b64(identity.publicKeyBytes),encryptionKey=encryptionKey)
    return value.copy(signature = b64(identity.sign(invitationBytes(value))))
}

internal fun verifyDirectInvitation(invitation: Invitation): Boolean = runCatching {
    invitation.version == 1 && invitation.signingKey.length in 1..2048 && invitation.signature.length in 1..3072 &&
        invitation.hosts.size <= 16 && invitation.port in 1..65535 &&
        verify(invitation.signingKey, invitation.fingerprint, invitationBytes(invitation), unb64(invitation.signature))
}.getOrDefault(false)
