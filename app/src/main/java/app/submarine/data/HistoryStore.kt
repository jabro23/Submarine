package app.submarine.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import app.submarine.core.Event
import app.submarine.core.EventLog
import app.submarine.core.GroupLine
import app.submarine.core.VaultState
import app.submarine.core.codec
import app.submarine.net.digest
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.SecureRandom
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * Keeps event order and delivery metadata in the same SQLite transaction. Each
 * record is encrypted with its name and part number as associated data.
 */
internal class HistoryStore(context: Context, private val files: EncryptedFiles) {
    private val path = File(context.filesDir, "history.sqlite")
    private var last: VaultState? = null
    private var layout:HistoryMetadata?=null
    private var stableGroups = emptySet<String>()
    private var dataKey: SecretKey? = null

    fun load(): VaultState? {
        layout=null
        val existed = path.exists()
        val saved = if (existed) open().use { database ->
            database.transaction { readState(database) }
        } else null
        if (saved != null) {
            last = saved
            if (files.exists(LEGACY)) files.delete(LEGACY)
            return saved
        }
        if (existed && !files.exists(LEGACY)) {
            error("Файл истории пуст или повреждён; автоматический сброс отключён")
        }
        if (!files.exists(LEGACY)) return null
        val legacy = codec.decodeFromString<VaultState>(files.read(LEGACY).toString(Charsets.UTF_8))
        save(legacy)
        return legacy
    }

    fun save(state: VaultState) {
        val previous = last
        var committedLayout=layout
        val previousGroups = previous?.groups.orEmpty().associateBy { it.id }
        val nextStableGroups = state.groups.filter { group ->
            group.id in stableGroups || previousGroups[group.id]?.lines !== group.lines
        }.mapTo(mutableSetOf()) { it.id }
        val existed = path.exists()
        open().use { database ->
            database.transaction {
                if (previous == null && existed && readState(database) != null) {
                    error("История не загружена; запись поверх существующей базы запрещена")
                }
                if (previous == null) database.delete(TABLE, null, null)
                val metadata = metadata(state,nextStableGroups)
                if (previous == null || metadata != metadata(previous,stableGroups)) {
                    if(state.events.size<2048) {
                        writeRecord(database, META, codec.encodeToString(metadata).toByteArray())
                        committedLayout=null
                    } else {
                        val compact=metadata.copy(state=metadata.state.copy(delivered=emptySet(),seen=emptySet(),
                            messageRoutes=emptyMap(),localTimelineTimes=emptyMap()))
                        val next=HistoryMetadata()
                        val key=historyKey(create=true)
                        next.encode(state,codec.encodeToJsonElement(compact).jsonObject,layout,PART_SIZE) { part,bytes ->
                            val encrypted=files.encrypt("history-db-$META-$part",bytes,key)
                            database.replaceOrThrow(TABLE,null,ContentValues().apply {
                                put("name",META)
                                put("part",part)
                                put("body",encrypted)
                            })
                        }
                        database.delete(TABLE,"name=? AND part>=?",arrayOf(META,next.size.toString()))
                        committedLayout=next
                    }
                }
                saveList(database, EVENTS, previous?.events.orEmpty(), state.events, eventBatch)
                for (group in state.groups) {
                    val old = previousGroups[group.id]?.lines.orEmpty()
                    if(group.id in nextStableGroups && old !== group.lines) {
                        val alreadyStable = group.id in stableGroups
                        saveGroupLines(database,groupKey(group.id),if(alreadyStable) old else emptyList(),group.lines)
                        if(!alreadyStable) saveList(database,groupKey(group.id),old,emptyList(),lineBatch)
                    }
                }
                val groupIds = state.groups.mapTo(mutableSetOf()) { it.id }
                for (id in previousGroups.keys - groupIds) {
                    if(id in stableGroups) saveGroupLines(database,groupKey(id),previousGroups.getValue(id).lines,emptyList())
                    else saveList(database, groupKey(id), previousGroups.getValue(id).lines, emptyList(), lineBatch)
                }
            }
        }
        last = state
        layout=committedLayout
        stableGroups = nextStableGroups
        if (files.exists(LEGACY)) files.delete(LEGACY)
    }

    private fun readState(database: SQLiteDatabase): VaultState? {
        val storedLayout=HistoryMetadata()
        val encoded = readRecord(database, META,storedLayout)
        if (encoded == null) {
            database.rawQuery("SELECT 1 FROM history_records LIMIT 1", null).use {
                check(!it.moveToFirst()) { "Отсутствуют метаданные истории" }
            }
            return null
        }
        val metadata = codec.decodeFromString<Metadata>(encoded)
        require(metadata.state.events.isEmpty() && metadata.state.groups.all { it.lines.isEmpty() })
        var repairedOrder=false
        val saved = metadata.state.copy(
            events = if(metadata.eventCount>=8192) loadEventPages(database,metadata.eventCount)
                else EventLog.indexed(loadList(database, EVENTS, metadata.eventCount, eventBatch)),
            groups = metadata.state.groups.map { group ->
                val count = metadata.lineCounts.getValue(group.id)
                val order = metadata.groupLineOrder[group.id]
                group.copy(lines = if(order==null) loadList(database, groupKey(group.id), count, lineBatch)
                    else {
                        // Older clients could store a repeated group line ID in the index.
                        // Verify every encrypted record and every distinct ID before repairing.
                        check(order.isNotEmpty() || count==0)
                        val unique=order.distinct()
                        val loaded=loadGroupLines(database,groupKey(group.id),unique)
                        if(unique.size!=count || unique.size!=order.size) repairedOrder=true
                        loaded
                    })
            }
        )
        stableGroups = metadata.groupLineOrder.keys
        if(repairedOrder) {
            // Keep the original encrypted metadata, and commit only the corrected index.
            // No message records, keys or attachment files are rewritten.
            if(!database.rawQuery("SELECT 1 FROM history_records WHERE name=? LIMIT 1",arrayOf("meta-repair-backup")).use { it.moveToFirst() }) {
                writeRecord(database,"meta-repair-backup",encoded.toByteArray())
            }
            writeRecord(database,META,codec.encodeToString(metadata(saved,stableGroups)).toByteArray())
            layout=null
            android.util.Log.i("SubmarineVault","Recovered duplicate group history index")
        } else layout=storedLayout
        return saved
    }

    private fun groupLineKey(prefix:String,id:String)="$prefix-line-${digest(id.toByteArray())}"

    private fun saveGroupLines(database:SQLiteDatabase,prefix:String,previous:List<GroupLine>,next:List<GroupLine>) {
        val old = previous.associateBy { it.id }.toMutableMap()
        for(line in next) {
            if(old.remove(line.id)!=line) writeRecord(database,groupLineKey(prefix,line.id),codec.encodeToString(line).toByteArray())
        }
        for(id in old.keys) deleteRecord(database,groupLineKey(prefix,id))
    }

    private fun loadGroupLines(database:SQLiteDatabase,prefix:String,order:List<String>):List<GroupLine> {
        val lines=HashMap<String,GroupLine>(order.size)
        scanRecords(database,"$prefix-line-*") { name,record ->
            val line=codec.decodeFromString<GroupLine>(record)
            check(name==groupLineKey(prefix,line.id) && lines.put(line.id,line)==null)
        }
        check(lines.size==order.size)
        return order.map { id -> lines.getValue(id) }
    }

    private fun scanRecords(database:SQLiteDatabase,pattern:String,consume:(String,String)->Unit) {
        val key=historyKey(create=false)
        database.query(TABLE,arrayOf("name","part","body"),"name GLOB ?",arrayOf(pattern),null,null,"name, part").use { cursor ->
            val output=ByteArrayOutputStream()
            var name=""
            var part=0
            fun finish() {
                if(name.isEmpty()) return
                consume(name,output.toString(Charsets.UTF_8.name()))
            }
            while(cursor.moveToNext()) {
                val next=cursor.getString(0)
                if(next!=name) {
                    finish()
                    output.reset()
                    name=next
                    part=0
                }
                check(cursor.getInt(1)==part) { "Повреждена запись истории" }
                output.write(files.decrypt("history-db-$name-$part",cursor.getBlob(2),PART_SIZE,key))
                part++
            }
            finish()
        }
    }

    // Only the owning thread touches SQLite. Keep a bounded number of encrypted
    // batches in flight, then publish the complete snapshot in original order.
    private fun loadEventPages(db:SQLiteDatabase,size:Int):List<Event> {
        val key=historyKey(create=false)
        val workers=java.util.concurrent.Executors.newFixedThreadPool(3)
        val queue=ArrayDeque<java.util.concurrent.Future<Pair<Int,List<Event>>>>()
        val pages=arrayOfNulls<List<Event>>((size-1)/BATCH_SIZE+1)
        val pool=ThreadLocal.withInitial { HashMap<String,String>() }
        fun drain() {
            val (index,page)=queue.removeFirst().get()
            check(pages[index]==null)
            pages[index]=page
        }
        try {
            db.query(TABLE,arrayOf("name","part","body"),"name GLOB ?",arrayOf("events-[0-9]*"),
                null,null,"name, part").use { cursor ->
                var name=""
                var chunks=ArrayList<ByteArray>()
                fun enqueue(record:String,parts:List<ByteArray>) {
                    if(parts.isEmpty()) return
                    val index=record.removePrefix("events-").toInt()
                    check(index in pages.indices)
                    queue.addLast(workers.submit(java.util.concurrent.Callable {
                        val bytes=if(parts.size==1) files.decrypt("history-db-$record-0",parts[0],PART_SIZE,key)
                            else ByteArrayOutputStream().apply {
                                parts.forEachIndexed { part,body ->
                                    write(files.decrypt("history-db-$record-$part",body,PART_SIZE,key))
                                }
                            }.toByteArray()
                        val events=codec.decodeFromString(eventBatch,bytes.decodeToString())
                        check(events.size==minOf(BATCH_SIZE,size-index*BATCH_SIZE))
                        val peers=checkNotNull(pool.get())
                        index to events.map { e ->
                            e.copy(chatId=peers.getOrPut(e.chatId) { e.chatId },origin=peers.getOrPut(e.origin) { e.origin })
                        }
                    }))
                    if(queue.size>=6 || parts.size>1) drain()
                }
                while(cursor.moveToNext()) {
                    val current=cursor.getString(0)
                    if(current!=name) {
                        enqueue(name,chunks)
                        name=current
                        chunks=ArrayList()
                    }
                    check(cursor.getInt(1)==chunks.size) { "Повреждена запись истории" }
                    chunks.add(cursor.getBlob(2))
                }
                enqueue(name,chunks)
            }
            while(queue.isNotEmpty()) drain()
            return EventLog.indexed(buildList(size) { for(page in pages) addAll(checkNotNull(page)) })
        } finally {
            workers.shutdownNow()
        }
    }

    private fun <T> loadList(database: SQLiteDatabase, prefix: String, size: Int, batch: ListSerializerType<T>): List<T> {
        require(size >= 0)
        if(size==0) return emptyList()
        val pages=MutableList<List<T>?>((size-1)/BATCH_SIZE+1) { null }
        scanRecords(database,"$prefix-[0-9]*") { name,record ->
            val index=name.removePrefix("$prefix-").toInt()
            check(index in pages.indices && pages[index]==null)
            val items=codec.decodeFromString(batch,record)
            check(items.size==minOf(BATCH_SIZE,size-index*BATCH_SIZE))
            pages[index]=items
        }
        return buildList(size) {
            for(page in pages) {
                addAll(checkNotNull(page))
            }
        }
    }

    private fun <T> saveList(
        database: SQLiteDatabase,
        prefix: String,
        previous: List<T>,
        next: List<T>,
        batch: ListSerializerType<T>
    ) {
        if (previous === next) return
        val start=if(next is EventLog && next.extends(previous)) previous.size/BATCH_SIZE*BATCH_SIZE else 0
        for (offset in start until maxOf(previous.size, next.size) step BATCH_SIZE) {
            val name = "$prefix-${offset / BATCH_SIZE}"
            if (offset >= next.size) {
                deleteRecord(database, name)
                continue
            }
            val part = next.subList(offset, minOf(next.size, offset + BATCH_SIZE))
            if (offset >= previous.size || part != previous.subList(offset, minOf(previous.size, offset + BATCH_SIZE))) {
                writeRecord(database, name, codec.encodeToString(batch, part).toByteArray())
            }
        }
    }

    private fun readRecord(database: SQLiteDatabase, name: String, stored:HistoryMetadata): String? =
        database.query(TABLE, arrayOf("part", "body"), "name = ?", arrayOf(name), null, null, "part").use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val key = historyKey(create = false)
            val output = ByteArrayOutputStream()
            var part = 0
            do {
                check(cursor.getInt(0) == part) { "Повреждена запись истории" }
                val bytes=files.decrypt("history-db-$name-$part", cursor.getBlob(1), PART_SIZE, key)
                stored.recordStoredPart(bytes)
                output.write(bytes)
                part++
            } while (cursor.moveToNext())
            output.toString(Charsets.UTF_8.name())
        }

    private fun writeRecord(database: SQLiteDatabase, name: String, bytes: ByteArray) {
        val key = historyKey(create = true)
        deleteRecord(database, name)
        for (offset in bytes.indices step PART_SIZE) {
            val part = offset / PART_SIZE
            val body = files.encrypt("history-db-$name-$part", bytes.copyOfRange(offset, minOf(bytes.size, offset + PART_SIZE)), key)
            database.insertOrThrow(TABLE, null, ContentValues().apply {
                put("name", name)
                put("part", part)
                put("body", body)
            })
        }
    }

    // Protect the database key with Android Keystore once. Individual SQLite
    // records can then be encrypted without a hardware operation per chunk.
    private fun historyKey(create: Boolean): SecretKey = dataKey ?: synchronized(keyLock) {
        dataKey ?: run {
            val bytes = if (files.exists(KEY_FILE)) files.read(KEY_FILE) else {
                check(create) { "Ключ истории недоступен" }
                ByteArray(32).also { generated ->
                    SecureRandom().nextBytes(generated)
                    files.write(KEY_FILE, generated)
                }
            }
            try {
                require(bytes.size == 32)
                SecretKeySpec(bytes, "AES").also { dataKey = it }
            } finally {
                bytes.fill(0)
            }
        }
    }

    private fun deleteRecord(database: SQLiteDatabase, name: String) {
        database.delete(TABLE, "name = ?", arrayOf(name))
    }

    private fun open(): SQLiteDatabase = SQLiteDatabase.openDatabase(
        path.path,
        null,
        SQLiteDatabase.CREATE_IF_NECESSARY
    ) { /* Keep a corrupt database intact for recovery. */ }.also { database ->
        try {
            database.execSQL("CREATE TABLE IF NOT EXISTS history_records (name TEXT NOT NULL, part INTEGER NOT NULL, body BLOB NOT NULL, PRIMARY KEY (name, part))")
            database.rawQuery("PRAGMA secure_delete = ON", null).use { result ->
                check(result.moveToFirst() && result.getInt(0) == 1)
            }
        } catch (error: Exception) {
            database.close()
            throw error
        }
    }

    private fun <T> SQLiteDatabase.transaction(block: () -> T): T {
        beginTransaction()
        try {
            return block().also { setTransactionSuccessful() }
        } finally {
            endTransaction()
        }
    }

    private fun metadata(state: VaultState, stable:Set<String>) = Metadata(
        state.copy(events = emptyList(), groups = state.groups.map { it.copy(lines = emptyList()) }),
        state.events.size,
        state.groups.associate { it.id to it.lines.size },
        state.groups.filter { it.id in stable }.associate { it.id to it.lines.map(GroupLine::id) }
    )

    private fun groupKey(id: String) = "group-${digest(id.toByteArray())}"

    @Serializable
    private data class Metadata(val state: VaultState, val eventCount: Int, val lineCounts: Map<String, Int>,
        val groupLineOrder:Map<String,List<String>> = emptyMap())

    private companion object {
        const val TABLE = "history_records"
        const val LEGACY = "history"
        const val KEY_FILE = "history-db-key-v1"
        const val META = "meta"
        const val EVENTS = "events"
        const val BATCH_SIZE = 32
        const val PART_SIZE = 128 * 1024
        val eventBatch = ListSerializer(Event.serializer())
        val lineBatch = ListSerializer(GroupLine.serializer())
        val keyLock = Any()
    }
}

private typealias ListSerializerType<T> = kotlinx.serialization.KSerializer<List<T>>
