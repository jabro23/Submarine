package app.submarine

import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.Repository
import app.submarine.net.*
import app.submarine.ui.invitationQrBitmap
import app.submarine.ui.invitationQrSize
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.WriterException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.KeyStore

class CloudCryptoTest {
    @Test fun oversizedXWingInvitationFitsQrAndReadsAsTheSameSignedInvite() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue("X-Wing unavailable on this Android provider",PostQuantumCloud.isSupported)
        val app=InstrumentationRegistry.getInstrumentation().targetContext
        val root=kotlin.io.path.createTempDirectory(app.cacheDir.toPath(),"invitation-qr-").toFile()
        val aliases=mutableListOf<String>()
        suspend fun client(label:String):Repository {
            val directory=File(root,label).apply { mkdirs() }
            val alias="invitation-qr-${newId()}".also(aliases::add)
            return Repository(object:ContextWrapper(app){override fun getFilesDir()=directory},Identity(alias)).also {
                it.load()
            }
        }
        fun readQr(link:String,postQuantum:Boolean):String {
            val modules=invitationQrBitmap(link,postQuantum)
            val side=invitationQrSize(modules.width,640)
            val image=Bitmap.createScaledBitmap(modules,side,side,false)
            return try {
                val pixels=IntArray(image.width*image.height)
                image.getPixels(pixels,0,image.width,0,0,image.width,image.height)
                QRCodeReader().decode(BinaryBitmap(HybridBinarizer(RGBLuminanceSource(image.width,image.height,pixels)))).text
            } finally {
                if(image!==modules) image.recycle()
                modules.recycle()
            }
        }
        try {
            val sender=client("sender")
            val receiver=client("receiver")
            sender.finishProfile("Я".repeat(32),"",null)
            sender.configureDisk("app:/submarine-test","https://disk.yandex.ru/d/"+"long-key-".repeat(40))
            val ordinary=sender.invitation()
            assertEquals(ordinary,readQr(ordinary,false))
            val original=sender.invitation(postQuantum=true)
            assertThrows(WriterException::class.java) { invitationQrBitmap(original,false) }
            val scanned=readQr(original,true)
            assertTrue(scanned.startsWith("${INVITATION_LINK_PREFIX}z/"))
            assertTrue(scanned.length<original.length)
            val signed=receiver.parseInvitation(original,requireSupportedTransport=true)
            assertEquals(3,signed.version)
            assertEquals(signed,receiver.parseInvitation(scanned,requireSupportedTransport=true))
            val altered=compactInvitationLink(encodeInvitationLink(signed.copy(name="Altered")))
            assertThrows(IllegalArgumentException::class.java) { receiver.parseInvitation(altered,requireSupportedTransport=true) }
        } finally {
            check(root.canonicalFile.parentFile==app.cacheDir.canonicalFile)
            root.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); aliases.forEach(::deleteEntry) }
        }
    }

    @Test fun xWingUsesDistinctEnvelopeAndVerifiesSender() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(),"xwing-test-").toFile()
        val senderName="submarine-xwing-sender-${newId()}"
        val receiverName="submarine-xwing-receiver-${newId()}"
        try {
            val sender=CloudCrypto(object:ContextWrapper(app){override fun getFilesDir()=File(root,"sender").apply {mkdirs()}},Identity(senderName))
            val receiver=CloudCrypto(object:ContextWrapper(app){override fun getFilesDir()=File(root,"receiver").apply {mkdirs()}},Identity(receiverName))
            val supported=PostQuantumCloud.isSupported
            val modern=try { receiver.invitation("Receiver","https://disk.yandex.ru/d/xwing-test",postQuantum=true) }
            catch(e: IllegalStateException) {
                assertFalse("The self-test must reject an unsupported provider",supported)
                assertEquals(2,receiver.invitation("Receiver","https://disk.yandex.ru/d/xwing-test").version)
                org.junit.Assume.assumeNoException("X-Wing unavailable on this Android provider",e)
                return
            }
            assertTrue("The self-test must accept a working provider",supported)
            assertEquals(3,modern.version)
            assertTrue(verifyCloudInvitation(modern))
            val classic=sender.invitation("Sender","https://disk.yandex.ru/d/xwing-test")
            fun asPeer(invite:Invitation)=Peer(invite.fingerprint,invite.name,"",diskUrl=invite.diskUrl,signingKey=invite.signingKey,encryptionKey=invite.encryptionKey)
            val payload="hybrid confidentiality".toByteArray()
            val envelope=sender.encrypt(asPeer(modern),payload)
            assertEquals(PostQuantumCloud.ENVELOPE_MARKER,java.nio.ByteBuffer.wrap(envelope).int)
            assertArrayEquals(payload,receiver.decrypt(asPeer(classic),envelope))
            val backup=sender.encryptHistory("batch.bin",payload,asPeer(modern))
            assertEquals(PostQuantumCloud.ENVELOPE_MARKER,java.nio.ByteBuffer.wrap(backup).int)
            assertArrayEquals(payload,sender.decryptHistory("batch.bin",backup))
            envelope[3]=0
            assertThrows(Exception::class.java) { receiver.decrypt(asPeer(classic),envelope) }
        } finally {
            root.deleteRecursively()
            KeyStore.getInstance("AndroidKeyStore").apply {load(null);deleteEntry(senderName);deleteEntry(receiverName)}
        }
    }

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
            val backup=crypto[0].encryptHistory("batch.bin",plain)
            assertArrayEquals(plain,crypto[0].decryptHistory("batch.bin",backup))
            assertThrows(Exception::class.java) { crypto[0].decryptHistory("other.bin",backup) }
            assertThrows(Exception::class.java) { crypto[1].decryptHistory("batch.bin",backup) }
            assertThrows(Exception::class.java) { crypto[0].decrypt(peers[0],backup) }
        } finally {
            roots.forEach { check(it.canonicalFile.parentFile == app.cacheDir.canonicalFile); it.deleteRecursively() }
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }; aliases.forEach { store.deleteEntry(it) }
        }
    }

    @Test fun signedDirectInvitationRejectsSubstitutionAndTampering() {
        val alias = "submarine-direct-test-${newId()}"
        try {
            val identity = Identity(alias)
            val invitation = signedDirectInvitation(identity, "Сосед", listOf("192.168.1.7"))
            assertEquals(1, invitation.version)
            assertTrue(verifyDirectInvitation(invitation))
            assertFalse(verifyDirectInvitation(invitation.copy(name = "Подмена")))
            assertFalse(verifyDirectInvitation(invitation.copy(hosts = listOf("192.168.1.8"))))
            assertFalse(verifyDirectInvitation(invitation.copy(signature = "")))
        } finally {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }
}
