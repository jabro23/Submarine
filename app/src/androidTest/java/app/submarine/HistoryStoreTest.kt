package app.submarine

import android.content.Context
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.Event
import app.submarine.core.GroupLine
import app.submarine.core.PinMark
import app.submarine.core.SubGroup
import app.submarine.core.VaultState
import app.submarine.core.codec
import app.submarine.data.EncryptedFiles
import app.submarine.data.HistoryStore
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class HistoryStoreTest {
    @Test fun migratesLegacyWithEventOrderAndDeliveryStateIntact() = inVault { context, files ->
        val first = Event(chatId = "one", origin = "self", text = "first")
        val second = Event(chatId = "two", origin = "peer", text = "second")
        val third = Event(chatId = "one", origin = "self", text = "third")
        val group = SubGroup("group", "self", "Divers", setOf("self", "peer"),
            lines = listOf(GroupLine("line", "peer", "Peer", "hello", 42)),
            reactions = mapOf("line" to mapOf("self" to "👍")),
            pendingLineIds = setOf("line"))
        val state = VaultState(events = listOf(first, second, third), groups = listOf(group),
            outbox = listOf(third.id), delivered = setOf(first.id), localTimelineTimes = mapOf(second.id to 43),
            chatPins = mapOf("one" to mapOf(first.id to PinMark(true, 1, "self"))))
        files.write("history", codec.encodeToString(state).toByteArray())
        val store = HistoryStore(context, files)
        assertEquals(state, store.load())
        assertFalse(files.exists("history"))

        val next = state.copy(events = listOf(first, third), groups = listOf(group.copy(lines = emptyList())), name = "Changed")
        store.save(next)
        assertEquals(next, HistoryStore(context, files).load())
    }

    @Test fun savesMoreThanEightMiBAndDoesNotRewriteHistoryForSettingChanges() = inVault { context, files ->
        val body = "z".repeat(16_000)
        val events = List(540) { Event(chatId = "chat", origin = "self", text = "$it:$body") }
        val state = VaultState(events = events)
        assertTrue(codec.encodeToString(state).toByteArray().size > 8 * 1024 * 1024)
        val store = HistoryStore(context, files)
        store.save(state)
        val path = File(context.filesDir, "history.sqlite").path
        fun firstCiphertext() = SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY).use { database ->
            database.rawQuery("SELECT body FROM history_records WHERE name = 'events-0' AND part = 0", null).use {
                assertTrue(it.moveToFirst())
                it.getBlob(0)
            }
        }
        val before = firstCiphertext()
        val next = state.copy(sendReadReceipts = false)
        store.save(next)
        assertArrayEquals(before, firstCiphertext())
        assertEquals(next, HistoryStore(context, files).load())
    }

    @Test fun failedSaveRollsBackMetadataAndMessagesTogether() = inVault { context, files ->
        val state = VaultState(events = listOf(Event(chatId = "chat", origin = "self", text = "before")))
        val store = HistoryStore(context, files)
        store.save(state)
        SQLiteDatabase.openDatabase(File(context.filesDir, "history.sqlite").path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("CREATE TRIGGER reject_event BEFORE INSERT ON history_records WHEN NEW.name = 'events-0' BEGIN SELECT RAISE(ABORT, 'test failure'); END")
        }
        val added = Event(chatId = "chat", origin = "self", text = "after")
        assertTrue(runCatching { store.save(state.copy(events = state.events + added, outbox = listOf(added.id))) }.isFailure)
        assertEquals(state, HistoryStore(context, files).load())
    }

    @Test fun evictingFirstGroupLineDoesNotRewriteSurvivingCiphertext() = inVault { context, files ->
        val lines=List(2000) { GroupLine("line-$it","peer","Peer","Row $it",it.toLong()) }
        val group=SubGroup("group","self","Divers",setOf("self","peer"),lines=lines)
        val state=VaultState(groups=listOf(group))
        val store=HistoryStore(context,files)
        fun ciphertext(id:String):ByteArray? {
            val prefix="group-${app.submarine.net.digest(group.id.toByteArray())}"
            val name="$prefix-line-${app.submarine.net.digest(id.toByteArray())}"
            return SQLiteDatabase.openDatabase(File(context.filesDir,"history.sqlite").path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
                db.rawQuery("SELECT body FROM history_records WHERE name = ? AND part = 0",arrayOf(name)).use {
                    if(it.moveToFirst()) it.getBlob(0) else null
                }
            }
        }
        store.save(state)
        val retained=lines[1000]
        val before=checkNotNull(ciphertext(retained.id))
        val added=GroupLine("new","peer","Peer","New row",2000)
        val updated=state.copy(groups=listOf(group.copy(lines=lines.drop(1)+added)))
        store.save(updated)
        assertNull(ciphertext(lines.first().id))
        assertArrayEquals(before,ciphertext(retained.id))
        assertEquals(updated,HistoryStore(context,files).load())
    }

    @Test fun duplicateGroupHistoryIndexRecoversWithoutDiscardingMessageRecords() = inVault { context,files ->
        val first=GroupLine("one","peer","Peer","one",100)
        val second=GroupLine("two","peer","Peer","two",200)
        val group=SubGroup("group","self","Divers",setOf("self","peer"),lines=listOf(first,second,first))
        val state=VaultState(groups=listOf(group))
        HistoryStore(context,files).save(state)
        val restored=state.copy(groups=listOf(group.copy(lines=listOf(first,second))))
        assertEquals(restored,HistoryStore(context,files).load())
        assertEquals(restored,HistoryStore(context,files).load())
        SQLiteDatabase.openDatabase(File(context.filesDir,"history.sqlite").path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT 1 FROM history_records WHERE name='meta-repair-backup' LIMIT 1",null).use {
                assertTrue(it.moveToFirst())
            }
        }
    }

    @Test fun damagedLegacyIsNotReplacedByAnEmptyHistory() = inVault { context, files ->
        files.write("history", "invalid JSON".toByteArray())
        assertTrue(runCatching { HistoryStore(context, files).load() }.isFailure)
        assertTrue(files.exists("history"))
        assertFalse(File(context.filesDir, "history.sqlite").exists())
    }

    @Test fun preservesCorruptDatabaseWithoutFallingBackToLegacy() = inVault { context, files ->
        val damaged = "not a database".toByteArray()
        val database = File(context.filesDir, "history.sqlite").apply { writeBytes(damaged) }
        files.write("history", codec.encodeToString(VaultState(name = "Old")).toByteArray())
        assertTrue(runCatching { HistoryStore(context, files).load() }.isFailure)
        assertArrayEquals(damaged, database.readBytes())
        assertTrue(files.exists("history"))
    }

    @Test fun emptyDatabaseIsRejectedInsteadOfSilentlyResettingHistory() = inVault { context, files ->
        val database = File(context.filesDir, "history.sqlite")
        database.parentFile?.mkdirs()
        database.writeBytes(ByteArray(0))
        assertTrue(runCatching { HistoryStore(context, files).load() }.isFailure)
        assertTrue(database.exists())
    }

    @Test fun saveWithoutLoadCannotOverwriteAnExistingDatabase() = inVault { context, files ->
        val state = VaultState(events = listOf(Event(chatId = "chat", origin = "self", text = "keep")))
        HistoryStore(context, files).save(state)
        val replacement = VaultState(events = listOf(Event(chatId = "chat", origin = "self", text = "replace")))
        assertTrue(runCatching { HistoryStore(context, files).save(replacement) }.isFailure)
        assertEquals(state, HistoryStore(context, files).load())
    }

    @Test fun largeMetadataSurvivesRollbackAndShrink() = inVault { context,files ->
        val events=List(4250) { i -> Event(chatId="peer",origin="peer",text="row $i") }
        val state=VaultState(events=events,seen=events.mapTo(hashSetOf()) { it.id },
            delivered=events.take(2000).mapTo(hashSetOf()) { it.id },localTimelineTimes=mapOf(events[0].id to 45L))
        val store=HistoryStore(context,files)
        store.save(state)
        val path=File(context.filesDir,"history.sqlite").path
        fun sql(statement:String) {
            SQLiteDatabase.openDatabase(path,null,SQLiteDatabase.OPEN_READWRITE).use { it.execSQL(statement) }
        }
        fun prefix()=SQLiteDatabase.openDatabase(path,null,SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT body FROM history_records WHERE name='meta' AND part=0",null).use {
                assertTrue(it.moveToFirst())
                it.getBlob(0)
            }
        }
        val before=prefix()
        val added=Event(chatId="peer",origin="self",text="next")
        val next=state.copy(events=events+added,outbox=listOf(added.id))
        sql("CREATE TRIGGER fail_append BEFORE INSERT ON history_records WHEN NEW.name LIKE 'events-%' BEGIN SELECT RAISE(ABORT,'rollback'); END")
        assertTrue(runCatching { store.save(next) }.isFailure)
        sql("DROP TRIGGER fail_append")
        assertEquals(state,HistoryStore(context,files).load())
        store.save(next)
        assertArrayEquals(before,prefix())
        assertEquals(next,HistoryStore(context,files).load())
        val reduced=next.copy(events=events.take(80),seen=emptySet(),delivered=emptySet(),outbox=emptyList())
        store.save(reduced)
        assertEquals(reduced,HistoryStore(context,files).load())
    }

    @Test fun largeReadBatchIsIdempotentAfterReopen() = inVault { context,files ->
        kotlinx.coroutines.runBlocking {
            val peer="a".repeat(64)
            val events=List(4000) { i -> Event(chatId=peer,origin=peer,text="message $i") }
            HistoryStore(context,files).save(VaultState(events=events,peers=listOf(app.submarine.core.Peer(peer,"Peer",""))))
            val repo=app.submarine.data.Repository(context).also { it.load() }
            repo.read(peer,events.takeLast(20).mapTo(hashSetOf()) { it.id })
            assertEquals(20,repo.state.value.outbox.size)
            repo.read(peer)
            repo.reportRead(peer)
            val current=checkNotNull(HistoryStore(context,files).load())
            assertEquals(4000,current.seen.size)
            assertEquals(4000,current.outbox.distinct().size)
            assertEquals(8000,current.events.size)
        }
    }

    private fun inVault(test: (Context, EncryptedFiles) -> Unit) {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val root = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "history-store-").toFile()
        val context = object : ContextWrapper(app) {
            override fun getFilesDir(): File = root
        }
        try {
            test(context, EncryptedFiles(context))
        } finally {
            root.deleteRecursively()
        }
    }
}
