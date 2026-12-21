package app.submarine.net

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.LruCache

/** Durable deduplication index. Only digests of mailbox and packet identifiers are stored. */
internal class DiskReceipts(context:Context,name:String="disk-receipts.db") : SQLiteOpenHelper(context,name,null,1) {
    private var mailbox=""
    private val known=LruCache<String,Boolean>(2048)
    @Volatile var revision=0L
        private set

    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE receipts (mailbox TEXT NOT NULL, packet TEXT NOT NULL, PRIMARY KEY (mailbox, packet)) WITHOUT ROWID")
    }

    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) = error("Unsupported receipt index upgrade")

    @Synchronized fun open(path:String,legacy:Set<String>) {
        val scope=digest(path.toByteArray())
        if(mailbox!=scope) {
            known.evictAll()
            mailbox=scope
        }
        recordAll(legacy)
    }

    @Synchronized fun recordAll(markers:Collection<String>) {
        if(markers.isEmpty()) return
        val db=writableDatabase
        var changed=false
        db.beginTransaction()
        try {
            for(marker in markers) changed=insert(db,packetKey(marker)) || changed
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        if(changed) revision++
    }

    @Synchronized fun recordedNames(peer:String,names:Collection<String>):Set<String> {
        val recorded=hashSetOf<String>()
        for(namesBatch in names.chunked(400)) {
            val unknown=linkedMapOf<String,String>()
            for(name in namesBatch) {
                val key=packetKey("$peer:$name")
                if(known.get(key)==true) recorded+=name else unknown[key]=name
            }
            if(unknown.isEmpty()) continue
            val placeholders=unknown.keys.joinToString(",") { "?" }
            readableDatabase.query("receipts",arrayOf("packet"),"mailbox=? AND packet IN ($placeholders)",
                (listOf(mailbox)+unknown.keys).toTypedArray(),null,null,null).use { rows ->
                while(rows.moveToNext()) {
                    val key=rows.getString(0)
                    known.put(key,true)
                    recorded+=unknown.getValue(key)
                }
            }
        }
        return recorded
    }

    @Synchronized operator fun contains(marker:String):Boolean {
        val key=packetKey(marker)
        if(known.get(key)==true) return true
        val exists=readableDatabase.query("receipts",arrayOf("packet"),"mailbox=? AND packet=?",
            arrayOf(mailbox,key),null,null,null).use { it.moveToFirst() }
        if(exists) known.put(key,true)
        return exists
    }

    @Synchronized fun record(marker:String) {
        val key=packetKey(marker)
        if(known.get(key)==true) return
        if(insert(writableDatabase,key)) revision++
        known.put(key,true)
    }

    /** One repair per mailbox event, retained even if the package needs repeated download attempts. */
    @Synchronized fun reopenMissingEvent(peer:String,id:String):Boolean {
        val repair=packetKey("repair:$peer:$id")
        val names=listOf("$peer:$id.bin","$peer:$id.meta").map(::packetKey)
        val db=writableDatabase
        db.beginTransaction()
        try {
            if(!insert(db,repair)) { db.setTransactionSuccessful(); return false }
            names.forEach { key -> db.delete("receipts","mailbox=? AND packet=?",arrayOf(mailbox,key)) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        names.forEach(known::remove)
        revision++
        return true
    }

    @Synchronized fun clear() {
        if(mailbox.isEmpty()) return
        writableDatabase.delete("receipts","mailbox=?",arrayOf(mailbox))
        known.evictAll()
        revision++
    }

    private fun packetKey(marker:String)=digest("$mailbox\n$marker".toByteArray())

    private fun insert(db:SQLiteDatabase,packet:String):Boolean =
        db.compileStatement("INSERT OR IGNORE INTO receipts(mailbox,packet) VALUES (?,?)").use { insert ->
            insert.bindString(1,mailbox)
            insert.bindString(2,packet)
            insert.executeUpdateDelete()>0
        }
}
