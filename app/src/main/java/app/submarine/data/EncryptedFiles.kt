package app.submarine.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import app.submarine.core.MAX_ATTACHMENT
import app.submarine.core.MAX_ATTACHMENT_MIB

/** Each record has an independent random GCM nonce. Names are bound as associated data. */
class EncryptedFiles(context: Context) {
    companion object { private val keyLock = Any() }
    private val directory = File(context.filesDir, "vault").apply { mkdirs() }
    private val key: SecretKey
    init {
        key = synchronized(keyLock) {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey("submarine-vault-v1", null) as? SecretKey) ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder("submarine-vault-v1", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build())
            generateKey()
        }
        }
    }
    private fun file(name: String): AtomicFile {
        require(name.matches(Regex("[a-zA-Z0-9-]+")))
        return AtomicFile(File(directory, "$name.enc"))
    }
    internal fun recordNames(prefix:String):List<String> =
        directory.list().orEmpty().asSequence().filter { it.startsWith(prefix) }
            .map { it.removeSuffix(".bak") }.filter { it.endsWith(".enc") }
            .map { it.removeSuffix(".enc") }.filter { it.matches(Regex("[a-zA-Z0-9-]+")) }
            .distinct().toList()

    fun delete(name: String) { file(name).delete() }
    fun exists(name: String) = file(name).baseFile.exists() || File(file(name).baseFile.path + ".bak").exists()
    internal fun lastModified(name:String):Long = file(name).baseFile.lastModified()
    internal fun recordSize(name:String):Long = file(name).baseFile.length()
    internal fun touch(name:String) {
        val target=file(name).baseFile
        val now=System.currentTimeMillis()
        if(target.isFile && now-target.lastModified()>60_000L) target.setLastModified(now)
    }
    fun write(name: String, bytes: ByteArray) {
        require(bytes.size <= if(name.startsWith("file-")) MAX_ATTACHMENT else 8 * 1024 * 1024) { "Превышен лимит записи: $MAX_ATTACHMENT_MIB МБ вложения или 8 МБ истории" }
        val data = encrypt(name, bytes)
        val target = file(name); val stream = target.startWrite()
        try { stream.write(data); target.finishWrite(stream) } catch (e: Exception) { target.failWrite(stream); throw e }
    }
    fun read(name: String): ByteArray {
        val limit = if(name.startsWith("file-")) MAX_ATTACHMENT else 8 * 1024 * 1024
        val data = file(name).openRead().use { require(it.channel.size() <= limit + 32) { "Файл хранилища превышает допустимый размер" }; it.readBytes() }
        return decrypt(name, data, limit + 3)
    }

    internal fun encrypt(name: String, bytes: ByteArray, secret: SecretKey = key): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, secret)
            updateAAD(name.toByteArray())
        }
        return byteArrayOf(1) + cipher.iv + cipher.doFinal(bytes)
    }

    internal fun decrypt(name: String, data: ByteArray, limit: Int, secret: SecretKey = key): ByteArray {
        require(data.size in 29..(limit + 29) && data[0] == 1.toByte()) { "Повреждено хранилище" }
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, data.copyOfRange(1,13)))
            updateAAD(name.toByteArray()); doFinal(data,13,data.size-13)
        }
    }
}
