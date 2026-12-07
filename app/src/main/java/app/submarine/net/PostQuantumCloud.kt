package app.submarine.net

import android.util.Log
import app.submarine.data.EncryptedFiles
import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.InsecureSecretKeyAccess
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.TinkProtoKeysetFormat
import com.google.crypto.tink.hybrid.HpkeParameters
import com.google.crypto.tink.hybrid.HybridConfig2026

/** X-Wing combines ML-KEM-768 and X25519. Tink supplies the HPKE implementation. */
internal object PostQuantumCloud {
    const val PRIVATE_KEY_FILE="cloud-key-xwing-v1"
    const val ENVELOPE_MARKER=-2
    private val config by lazy { HybridConfig2026.get() }
    private val parameters by lazy {
        HpkeParameters.builder()
            .setKemId(HpkeParameters.KemId.X_WING)
            .setKdfId(HpkeParameters.KdfId.HKDF_SHA256)
            .setAeadId(HpkeParameters.AeadId.AES_128_GCM)
            .setVariant(HpkeParameters.Variant.NO_PREFIX)
            .build()
    }

    // Test the same crypto path as invitation creation without saving a profile key.
    val isSupported: Boolean by lazy {
        try {
            val handle=KeysetHandle.generateNew(parameters,config)
            TinkProtoKeysetFormat.serializeKeysetWithoutSecret(checkedPublicKey(handle))
            val encoded=TinkProtoKeysetFormat.serializeKeyset(handle,InsecureSecretKeyAccess.get(),config)
            try { checkedPublicKey(importPrivate(encoded)) } finally { encoded.fill(0) }
            Log.i("SubmarineXWing","X-Wing provider self-test passed")
            true
        } catch(e: Exception) {
            Log.i("SubmarineXWing","X-Wing self-test failed",e)
            false
        } catch(e: LinkageError) {
            Log.i("SubmarineXWing","X-Wing provider unavailable",e)
            false
        }
    }

    fun supportsInvitation(files: EncryptedFiles): Boolean = isSupported && try {
        if(files.exists(PRIVATE_KEY_FILE)) {
            val encoded=files.read(PRIVATE_KEY_FILE)
            try { TinkProtoKeysetFormat.serializeKeysetWithoutSecret(checkedPublicKey(importPrivate(encoded))) }
            finally { encoded.fill(0) }
        }
        true
    } catch(e: Exception) {
        Log.i("SubmarineXWing","Saved X-Wing key could not be used",e)
        false
    }

    fun importPublic(bytes: ByteArray): KeysetHandle? = runCatching {
        TinkProtoKeysetFormat.parseKeysetWithoutSecret(bytes,config).takeIf { it.primary.key.parameters==parameters }
    }.getOrNull()

    fun importPrivate(bytes: ByteArray): KeysetHandle {
        val handle=TinkProtoKeysetFormat.parseKeyset(bytes,InsecureSecretKeyAccess.get(),config)
        require(handle.primary.key.parameters==parameters)
        return handle
    }

    fun encrypt(handle: KeysetHandle, plain: ByteArray, context: ByteArray): ByteArray =
        handle.getPrimitive(config,HybridEncrypt::class.java).encrypt(plain,context)

    fun decrypt(handle: KeysetHandle, encrypted: ByteArray, context: ByteArray): ByteArray =
        handle.getPrimitive(config,HybridDecrypt::class.java).decrypt(encrypted,context)

    private fun checkedPublicKey(handle: KeysetHandle): KeysetHandle {
        val public=handle.publicKeysetHandle
        val probe=byteArrayOf(1,2,3)
        check(decrypt(handle,encrypt(public,probe,probe),probe).contentEquals(probe))
        return public
    }

    @Synchronized fun publicKey(files: EncryptedFiles): ByteArray {
        try {
            val handle=if(files.exists(PRIVATE_KEY_FILE)) importPrivate(files.read(PRIVATE_KEY_FILE))
                else KeysetHandle.generateNew(parameters,config)
            val public=checkedPublicKey(handle)
            if(!files.exists(PRIVATE_KEY_FILE)) {
                files.write(PRIVATE_KEY_FILE,TinkProtoKeysetFormat.serializeKeyset(handle,InsecureSecretKeyAccess.get(),config))
            }
            return TinkProtoKeysetFormat.serializeKeysetWithoutSecret(public,config)
        } catch(e:Exception) {
            Log.w("SubmarineXWing","Failed to create a post-quantum invitation",e)
            throw IllegalStateException("X-Wing недоступен в криптографическом провайдере этого Android",e)
        }
    }
}
