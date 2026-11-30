package app.submarine

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.net.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.KeyStore

class CloudCryptoTest {
    @Test fun signedInvitationsAndEncryptedPacketsRejectTamperingAndWrongRecipient() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val roots = (1..3).map { File(app.cacheDir,"crypto-test-${newId()}").apply { mkdirs() } }
        val aliases = (1..3).map { "submarine-cloud-test-${newId()}" }
        try {
            val identities = aliases.map { Identity(it) }
            val crypto = roots.mapIndexed { i,path -> CloudCrypto(object : ContextWrapper(app) { override fun getFilesDir() = path },identities[i]) }
            val invites = crypto.mapIndexed { i,c -> c.invitation("User $i","https://disk.yandex.ru/d/test-$i") }
            invites.forEach { assertTrue(verifyCloudInvitation(it)) }
            assertFalse(verifyCloudInvitation(invites[0].copy(name = "Forged")))
            val peers = invites.map { Peer(it.fingerprint,it.name,"",diskUrl = it.diskUrl,signingKey = it.signingKey,encryptionKey = it.encryptionKey) }
            val plain = "Сообщение и параметры звонка".toByteArray()
            val envelope = crypto[0].encrypt(peers[1],plain)
            assertFalse(envelope.toString(Charsets.UTF_8).contains("Сообщение"))
            assertArrayEquals(plain,crypto[1].decrypt(peers[0],envelope))
            assertThrows(Exception::class.java) { crypto[2].decrypt(peers[0],envelope) }
            assertThrows(Exception::class.java) { crypto[1].decrypt(peers[2],envelope) }
            envelope[envelope.lastIndex] = (envelope.last().toInt() xor 1).toByte()
            assertThrows(Exception::class.java) { crypto[1].decrypt(peers[0],envelope) }
        } finally {
            roots.forEach { check(it.canonicalFile.parentFile == app.cacheDir.canonicalFile); it.deleteRecursively() }
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }; aliases.forEach { store.deleteEntry(it) }
        }
    }
}
