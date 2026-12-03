package app.submarine

import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.newId
import app.submarine.net.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Explicitly invoked probe: one temporary app-folder, no personal files or contact traffic. */
class DiskApiProbeTest {
    @Test fun appFolderPublicationAndAnonymousRead() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val account = YandexAccount(context)
        assumeTrue("Требуется сохранённый вход Яндекса",account.isSignedIn())
        val api = DiskApi(account)
        val root = "app:/submarine-probe-${newId()}"
        var created = false
        var stage = "create"
        try {
            api.mkdir(root); created = true; println("DISK_PROBE: folder created")
            stage = "publish"; val url = api.publish(root); println("DISK_PROBE: publication succeeded")
            val name = "${newId()}.bin"
            val bytes = ByteArray(256).also { java.security.SecureRandom().nextBytes(it) }
            stage = "upload metadata packet"; api.uploadSmall("$root/$name",bytes)
            stage = "list packet"; assertTrue(api.list(url,"/").contains(name.removeSuffix(".bin")+".meta"))
            stage = "read packet"; assertArrayEquals(bytes,api.downloadSmall(url,"/"+name.removeSuffix(".bin")+".meta"))
            println("DISK_PROBE: metadata packet verified")
            stage = "retry committed packet"
            api.uploadSmall("$root/$name",ByteArray(256) { 9 })
            assertArrayEquals(bytes,api.downloadSmall(url,"/"+name.removeSuffix(".bin")+".meta"))
            val partial = "${newId()}.bin"
            val partialRoot = "$root/"+partial.removeSuffix(".bin")+".meta"
            api.mkdir(partialRoot); api.mkdir("$partialRoot/p000_legacyPartialCiphertext")
            stage = "resume incomplete legacy packet"
            api.uploadSmall("$root/$partial",bytes)
            assertArrayEquals(bytes,api.downloadSmall(url,"/"+partial.removeSuffix(".bin")+".meta"))
            println("DISK_PROBE: immutable retry and incomplete legacy recovery verified")

        } catch(e: Exception) { throw AssertionError("Disk probe stage: $stage",e) } finally { if(created) { api.remove(root); println("DISK_PROBE: temporary folder removed") } }
    }
}
