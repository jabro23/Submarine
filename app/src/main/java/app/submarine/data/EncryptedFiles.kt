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
    fun delete(name: String) { file(name).delete() }
    fun exists(name: String) = file(name).baseFile.exists() || File(file(name).baseFile.path + ".bak").exists()
    fun write(name: String, bytes: ByteArray) {
        require(bytes.size <= if(name.startsWith("file-")) MAX_ATTACHMENT else 8 * 1024 * 1024) { "Превышен лимит записи: 10 МБ вложения или 8 МБ истории" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key); updateAAD(name.toByteArray()) }
        val data = byteArrayOf(1) + cipher.iv + cipher.doFinal(bytes)
        val target = file(name); val stream = target.startWrite()
        try { stream.write(data); target.finishWrite(stream) } catch (e: Exception) { target.failWrite(stream); throw e }
    }
    fun read(name: String): ByteArray {
        val limit = if(name.startsWith("file-")) MAX_ATTACHMENT else 8 * 1024 * 1024
        val data = file(name).openRead().use { require(it.channel.size() <= limit + 32) { "Файл хранилища превышает допустимый размер" }; it.readBytes() }
        require(data.size >= 29 && data[0] == 1.toByte()) { "Повреждено хранилище" }
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data.copyOfRange(1,13)))
            updateAAD(name.toByteArray()); doFinal(data,13,data.size-13)
        }
    }
}
