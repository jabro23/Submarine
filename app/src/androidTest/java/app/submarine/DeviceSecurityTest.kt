package app.submarine

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.drawable.Animatable2
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.widget.ImageView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.*
import app.submarine.data.EncryptedFiles
import app.submarine.net.Identity
import app.submarine.data.SHORT_GIF_REPEAT_COUNT
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.*
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.*
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

@RunWith(AndroidJUnit4::class)
class DeviceSecurityTest {
    @Test fun localVaultRoundTripAndTamperRejection() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val folder = File(app.cacheDir,"submarine-vault-test-${UUID.randomUUID()}").apply { mkdirs() }
        val context = object : ContextWrapper(app) { override fun getFilesDir() = folder }
        try {
            val vault = EncryptedFiles(context)
            val text = "Сообщение, которое не должно попасть в открытый файл 🌊".toByteArray()
            vault.write("test",text)
            assertArrayEquals(text,vault.read("test"))
            val target = File(folder,"vault/test.enc")
            val encrypted = target.readBytes()
            assertFalse(encrypted.toString(Charsets.UTF_8).contains("Сообщение"))
            encrypted[encrypted.lastIndex] = (encrypted.last().toInt() xor 1).toByte()
            target.writeBytes(encrypted)
            assertThrows(Exception::class.java) { vault.read("test") }
        } finally { check(folder.canonicalFile.parentFile == app.cacheDir.canonicalFile); folder.deleteRecursively() }
    }

    @Test fun mutualTlsAcceptsPinnedPeerAndRejectsUnknownPeer() {
        val serverAlias = "submarine-test-server-${UUID.randomUUID()}"
        val clientAlias = "submarine-test-client-${UUID.randomUUID()}"
        val serverIdentity = Identity(serverAlias); val clientIdentity = Identity(clientAlias)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val server = serverIdentity.context { setOf(clientIdentity.id) }.serverSocketFactory.createServerSocket(0) as SSLServerSocket
            server.needClientAuth = true; server.enabledProtocols = arrayOf("TLSv1.3"); server.soTimeout = 8_000
            server.use {
                val received = executor.submit<String> { (server.accept() as SSLSocket).use { socket ->
                    socket.soTimeout = 8_000
                    try { socket.startHandshake() } catch(e: Exception) { android.util.Log.e("SubmarineTest","TLS server handshake",e); throw e }
                    val value = readFrame(DataInputStream(socket.inputStream))
                    writeFrame(DataOutputStream(socket.outputStream),"ack:$value")
                    value
                } }
                (clientIdentity.context { setOf(serverIdentity.id) }.socketFactory.createSocket("127.0.0.1",server.localPort) as SSLSocket).use { socket ->
                    socket.soTimeout = 8_000; socket.enabledProtocols = arrayOf("TLSv1.3"); socket.startHandshake()
                    assertEquals("TLSv1.3",socket.session.protocol)
                    writeFrame(DataOutputStream(socket.outputStream),"Submarine 🌊")
                    assertEquals("ack:Submarine 🌊",readFrame(DataInputStream(socket.inputStream)))
                }
                assertEquals("Submarine 🌊",received.get(8,TimeUnit.SECONDS))
                val denied = executor.submit { (server.accept() as SSLSocket).use { socket -> socket.soTimeout = 8_000; runCatching { socket.startHandshake(); readFrame(DataInputStream(socket.inputStream)) } } }
                assertThrows(Exception::class.java) {
                    (clientIdentity.context { setOf("0".repeat(64)) }.socketFactory.createSocket("127.0.0.1",server.localPort) as SSLSocket).use { socket -> socket.soTimeout = 8_000; socket.startHandshake() }
                }
                denied.get(8,TimeUnit.SECONDS)
            }
        } finally {
            executor.shutdownNow()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(serverAlias); deleteEntry(clientAlias) }
        }
    }

    @Test fun gifStopsAfterFinitePlaybackAndCanRestart() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bytes = instrumentation.context.assets.open("loop.gif").use { it.readBytes() }
        val attachment=Attachment(newId(),"loop.gif","application/octet-stream",bytes.size,app.submarine.net.digest(bytes))
        assertTrue(attachment.canSaveFromQuickMenu())
        val previews=app.submarine.data.AttachmentCache(instrumentation.targetContext)
        val messageKey=newId()
        assertTrue(previews.claimGifPlayback(messageKey))
        val reopened=app.submarine.data.AttachmentCache(instrumentation.targetContext)
        assertFalse(reopened.claimGifPlayback(messageKey))
        kotlinx.coroutines.runBlocking {
            assertTrue(reopened.load("fixture",attachment,false,still=true) {bytes} is android.graphics.drawable.BitmapDrawable)
            assertTrue(reopened.load("fixture",attachment,false) {bytes} is AnimatedImageDrawable)
        }
        val drawable = ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) as AnimatedImageDrawable
        drawable.repeatCount = SHORT_GIF_REPEAT_COUNT
        assertEquals(2,drawable.repeatCount)
        val handler = Handler(Looper.getMainLooper())
        fun main(action: () -> Unit) {
            val future = FutureTask { action() }
            handler.post(future)
            future.get(8,TimeUnit.SECONDS)
        }
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        var ended = CountDownLatch(1)
        main {
            val view = ImageView(activity).apply { setImageDrawable(drawable) }
            activity.setContentView(view)
            drawable.registerAnimationCallback(object : Animatable2.AnimationCallback() { override fun onAnimationEnd(value: Drawable?) { ended.countDown() } })
            drawable.start()
        }
        try {
            assertTrue("GIF never stopped",ended.await(6,TimeUnit.SECONDS))
            assertFalse(drawable.isRunning)
            ended = CountDownLatch(1)
            main { drawable.stop(); drawable.start() }
            assertTrue("GIF did not finish after restart",ended.await(6,TimeUnit.SECONDS))
            assertFalse(drawable.isRunning)
        } finally { main { drawable.stop(); drawable.clearAnimationCallbacks(); activity.finish() } }
    }
}
