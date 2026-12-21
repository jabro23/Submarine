package app.submarine.net

import app.submarine.core.newId
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AttachmentArchiveStoreTest {
    private val data="attachment content".encodeToByteArray()
    private val first=newId()
    private val second=newId()
    private val record=ArchivedAttachment("app:/submarine-${newId()}-attachments-v1",
        archiveObjectName(ByteArray(32){7},digest(data)),digest(data),data.size)
    private val blob="${record.root}/blobs/${record.name}.bin"
    private val storage=MemoryStorage()
    private val store=AttachmentArchiveStore(storage,{ _,bytes -> byteArrayOf(42)+bytes },
        { _,bytes -> require(bytes.first()==42.toByte()); bytes.copyOfRange(1,bytes.size) })

    @Test fun oneObjectWithIndependentReferences()=runBlocking {
        val saved=store.backup(record,first,data)
        val other=store.backup(record,second,data)
        assertTrue(saved.verified)
        assertEquals(saved,other)
        assertEquals(1,storage.uploads)
        store.forget(saved,first)
        assertArrayEquals(data,store.restore(other))
        store.forget(other,second)
        assertFalse(storage.objects.containsKey(blob))
    }

    @Test fun retryAfterCommittedUploadWithoutResponseReusesObject()=runBlocking {
        storage.failAfterUpload=true
        assertTrue(runCatching { store.backup(record,first,data) }.isFailure)
        assertTrue(storage.objects.containsKey(blob))
        storage.failAfterUpload=false
        val saved=store.backup(record,first,data)
        assertTrue(saved.verified)
        assertArrayEquals(data,store.restore(saved))
        assertEquals(1,storage.uploads)
    }

    @Test fun badRemoteHashCannotConfirmArchive()=runBlocking {
        storage.wrongHash=true
        assertTrue(runCatching { store.backup(record,first,data) }.isFailure)
        assertFalse(record.verified)
    }

    @Test fun lostConnectivityLeavesRecoverableOwnLockAndReference()=runBlocking {
        storage.disconnectAfterUpload=true
        assertTrue(runCatching { store.backup(record,first,data) }.isFailure)
        assertTrue(storage.objects.containsKey(blob))
        assertTrue(storage.directories.contains("${record.root}/locks/${record.name}/$first"))
        storage.offline=false
        storage.disconnectAfterUpload=false
        val saved=store.backup(record,first,data)
        assertTrue(saved.verified)
        assertEquals(1,storage.uploads)
        assertArrayEquals(data,store.restore(saved))
    }

    @Test fun missingServerHashRequiresReadback()=runBlocking {
        storage.omitHash=true
        val saved=store.backup(record,first,data)
        assertTrue(saved.verified)
        assertEquals(1,storage.downloads)
        assertArrayEquals(data,store.restore(saved))
    }

    @Test fun alteredObjectCannotBeRestored()=runBlocking {
        val saved=store.backup(record,first,data)
        storage.objects[blob]=byteArrayOf(42)+ByteArray(data.size)
        assertFalse(store.isVerified(saved))
        assertTrue(runCatching { store.restore(saved) }.isFailure)
    }

    @Test fun foreignLockCannotBeRemoved()=runBlocking {
        val lock="${record.root}/locks/${record.name}"
        storage.mkdir(lock)
        storage.mkdir("$lock/$second")
        assertTrue(runCatching { store.backup(record,first,data) }.isFailure)
        assertTrue(storage.directoryExists("$lock/$second"))
        assertEquals(0,storage.uploads)
    }

    @Test fun namesAreScopedToProfileSecret() {
        assertEquals(record.name,archiveObjectName(ByteArray(32){7},digest(data)))
        assertNotEquals(record.name,archiveObjectName(ByteArray(32){8},digest(data)))
    }

    private class MemoryStorage:AttachmentArchiveStorage {
        val directories=mutableSetOf<String>()
        val objects=mutableMapOf<String,ByteArray>()
        var uploads=0
        var failAfterUpload=false
        var wrongHash=false
        var omitHash=false
        var disconnectAfterUpload=false
        var offline=false
        var downloads=0

        override suspend fun mkdir(path:String) { directories.add(path) }
        override suspend fun createExclusiveDirectory(path:String)=directories.add(path)
        override suspend fun directoryExists(path:String)=path in directories
        override suspend fun hasChildren(path:String)=directories.any { it.startsWith("$path/") }
        override suspend fun metadata(path:String):ArchiveMetadata? {
            check(!offline)
            return objects[path]?.let {
                ArchiveMetadata(it.size,if(omitHash) null else if(wrongHash) "0".repeat(64) else digest(it))
            }
        }
        override suspend fun upload(path:String,bytes:ByteArray) {
            uploads++
            objects[path]=bytes.copyOf()
            if(disconnectAfterUpload) offline=true
            check(!failAfterUpload)
        }
        override suspend fun download(path:String):ByteArray {
            check(!offline)
            downloads++
            return objects.getValue(path).copyOf()
        }
        override suspend fun remove(path:String) {
            check(!offline)
            directories.removeAll { it==path || it.startsWith("$path/") }
            objects.keys.removeAll { it==path || it.startsWith("$path/") }
        }
    }
}
