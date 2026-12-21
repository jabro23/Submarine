package app.submarine.core

import com.google.crypto.tink.BinaryKeysetReader
import com.google.crypto.tink.BinaryKeysetWriter
import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.hybrid.HybridConfig
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
private data class CloudTestPayload(val packet: Packet? = null, val ack: String? = null)

private fun b64(value: ByteArray) = Base64.getEncoder().encodeToString(value)
private fun unb64(value: String) = Base64.getDecoder().decode(value)
private fun digest(value: ByteArray) =
    MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }
private fun bytes(value: Invitation) = codec.encodeToString(value.copy(signature = "")).encodeToByteArray()
private fun binding(sender: String, receiver: String) = "submarine-cloud-v1\n$sender\n$receiver".encodeToByteArray()

private fun verify(peer: Invitation, data: ByteArray, proof: ByteArray): Boolean {
    val der = unb64(peer.signingKey)
    check(digest(der) == peer.fingerprint)
    return Signature.getInstance("SHA256withECDSA").run {
        initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der)))
        update(data)
        verify(proof)
    }
}

private fun sign(directory: File, data: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
    val key = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(directory.resolve("kotlin-signing.key").readBytes()))
    initSign(key)
    update(data)
    sign()
}

fun main(args: Array<String>) {
    HybridConfig.register()
    val directory = File(args[1])
    val name = "Кот 🐈 / e\u0301 \" \\ \u000b"
    when (args[0]) {
        "invitations" -> {
            val signing = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            directory.resolve("kotlin-signing.key").writeBytes(signing.private.encoded)
            val hybrid = KeysetHandle.generateNew(KeyTemplates.get("DHKEM_X25519_HKDF_SHA256_HKDF_SHA256_AES_256_GCM"))
            CleartextKeysetHandle.write(hybrid, BinaryKeysetWriter.withFile(directory.resolve("kotlin-hpke.key")))
            val public = ByteArrayOutputStream().also {
                hybrid.publicKeysetHandle.writeNoSecret(BinaryKeysetWriter.withOutputStream(it))
            }.toByteArray()
            val direct = Invitation(fingerprint = digest(signing.public.encoded), name = name,
                hosts = listOf("127.0.0.1", "::1"), signingKey = b64(signing.public.encoded))
            val cloud = direct.copy(version = 2, hosts = emptyList(), diskUrl = "https://disk.yandex.ru/d/kotlin",
                encryptionKey = b64(public))
            for ((file, invite) in listOf("direct" to direct, "cloud" to cloud)) {
                val signed = invite.copy(signature = b64(sign(directory, bytes(invite))))
                val link = encodeInvitationLink(signed)
                directory.resolve("kotlin-$file").writeText(link)
                directory.resolve("kotlin-$file-compact").writeText(compactInvitationLink(link))
                directory.resolve("kotlin-$file-unsigned.json").writeBytes(bytes(invite))
            }
        }
        "packet" -> {
            for (file in listOf("swift-direct", "swift-direct-compact", "swift-cloud", "swift-cloud-compact")) {
                val peer = decodeInvitationLink(directory.resolve(file).readText())
                check(peer.name == name)
                check(verify(peer, bytes(peer), unb64(peer.signature)))
            }
            val peer = decodeInvitationLink(directory.resolve("swift-cloud").readText())
            val own = decodeInvitationLink(directory.resolve("kotlin-cloud").readText())
            val event = Event(chatId = peer.fingerprint, origin = own.fingerprint, text = "Android → iOS 🐈 e\u0301")
            val payload = CloudTestPayload(packet = Packet(name = name, status = "", event = event))
            val compressed = ByteArrayOutputStream().also { out ->
                DeflaterOutputStream(out).use { it.write(codec.encodeToString(payload).encodeToByteArray()) }
            }.toByteArray()
            val aad = binding(own.fingerprint, peer.fingerprint)
            val key = KeysetHandle.readNoSecret(BinaryKeysetReader.withBytes(unb64(peer.encryptionKey)))
            val ciphertext = key.getPrimitive(HybridEncrypt::class.java).encrypt(compressed, aad)
            val proof = sign(directory, aad + ciphertext)
            DataOutputStream(directory.resolve("kotlin-packet").outputStream()).use {
                it.writeInt(proof.size)
                it.write(proof)
                it.write(ciphertext)
            }
            println("Kotlin verified 4 Swift invitations and wrote an Android-format Tink packet.")
        }
        "verify" -> {
            val peer = decodeInvitationLink(directory.resolve("swift-cloud").readText())
            val own = decodeInvitationLink(directory.resolve("kotlin-cloud").readText())
            val input = DataInputStream(directory.resolve("swift-packet").inputStream())
            val (signature, ciphertext) = input.use {
                val size = it.readInt()
                check(size in 8..2048)
                it.readNBytes(size) to it.readBytes()
            }
            val aad = binding(peer.fingerprint, own.fingerprint)
            check(verify(peer, aad + ciphertext, signature))
            val key = CleartextKeysetHandle.read(BinaryKeysetReader.withFile(directory.resolve("kotlin-hpke.key")))
            val compressed = key.getPrimitive(HybridDecrypt::class.java).decrypt(ciphertext, aad)
            val json = InflaterInputStream(compressed.inputStream()).bufferedReader().use { it.readText() }
            val received = codec.decodeFromString<CloudTestPayload>(json).packet!!
            check(received.name == name && received.event?.text == "iOS → Android 🐈 e\u0301")
            check(received.event?.origin == peer.fingerprint && received.event?.chatId == own.fingerprint)
            println("Kotlin verified the iOS signature and decrypted/decoded the iOS packet.")
        }
        else -> error("Unknown test command")
    }
}
