package app.submarine.net

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Durable deduplication index. Only digests of mailbox and packet identifiers are stored. */
internal class DiskReceipts(context:Context,name:String="disk-receipts.db") : SQLiteOpenHelper(context,name,null,1) {
    private var mailbox=""
    private val receipts=hashSetOf<String>()
    @Volatile var revision=0L
        private set

    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE receipts (mailbox TEXT NOT NULL, packet TEXT NOT NULL, PRIMARY KEY (mailbox, packet)) WITHOUT ROWID")
    }

    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) = error("Unsupported receipt index upgrade")

    @Synchronized fun open(path:String,legacy:Set<String>) {
        val scope=digest(path.toByteArray())
        if(mailbox!=scope) {
            val loaded=hashSetOf<String>()
            readableDatabase.query("receipts",arrayOf("packet"),"mailbox=?",arrayOf(scope),null,null,null).use { rows ->
                while(rows.moveToNext()) loaded+=rows.getString(0)
            }
            receipts.clear()
            receipts.addAll(loaded)
            mailbox=scope
        }
        if(legacy.isEmpty()) return
        recordAll(legacy)
    }

    @Synchronized fun recordAll(markers:Collection<String>) {
        val hashes=markers.map(::packetKey).filterNot(receipts::contains)
        if(hashes.isEmpty()) return
        val db=writableDatabase
        db.beginTransaction()
        try {
            hashes.forEach(::insert)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        receipts.addAll(hashes)
        revision++
    }

    @Synchronized operator fun contains(marker:String)=packetKey(marker) in receipts

    @Synchronized fun record(marker:String) {
        val key=packetKey(marker)
        if(key in receipts) return
        insert(key)
        receipts+=key
        revision++
    }

    @Synchronized fun clear() {
        if(mailbox.isEmpty()) return
        writableDatabase.delete("receipts","mailbox=?",arrayOf(mailbox))
        receipts.clear()
        revision++
    }

    private fun packetKey(marker:String)=digest("$mailbox\n$marker".toByteArray())

    private fun insert(packet:String) {
        writableDatabase.insertWithOnConflict("receipts",null,ContentValues().apply {
            put("mailbox",mailbox)
            put("packet",packet)
        },SQLiteDatabase.CONFLICT_IGNORE)
    }
}
