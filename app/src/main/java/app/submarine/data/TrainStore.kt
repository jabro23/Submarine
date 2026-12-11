package app.submarine.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.JsonReader
import android.util.JsonToken
import app.submarine.core.TrainStation
import app.submarine.core.trainSearchText
import app.submarine.core.trainSearchSeparators
import java.io.InputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import app.submarine.net.TrainTrip
import app.submarine.net.TrainStop

internal const val TRAIN_CACHE_TTL=86_400_000L
internal const val TRAIN_RECENT_SCHEDULE_MS=15_000L

@Serializable internal data class TrainScheduleCache(val updated:Long,val rows:List<TrainTrip>)
@Serializable internal data class TrainThreadCache(val updated:Long,val stops:List<TrainStop>)

internal class TrainStore(context:Context,databaseName:String="train-macro-cache.db"):
    SQLiteOpenHelper(context.applicationContext,databaseName,null,2) {
    companion object {
        @Volatile private var instance:TrainStore?=null
        fun get(context:Context):TrainStore=instance ?: synchronized(this) {
            instance ?: TrainStore(context.applicationContext).also { instance=it }
        }
    }
    private val app=context.applicationContext
    private val secrets by lazy { EncryptedFiles(app) }
    override fun onCreate(db:SQLiteDatabase) {
        db.execSQL("CREATE TABLE places(id INTEGER PRIMARY KEY,parent INTEGER NOT NULL,kind INTEGER NOT NULL,title TEXT,search TEXT)")
        db.execSQL("CREATE INDEX place_titles ON places(kind,search,parent)")
        db.execSQL("CREATE TABLE stations(code TEXT PRIMARY KEY,city INTEGER NOT NULL,title TEXT NOT NULL,search TEXT NOT NULL)")
        db.execSQL("CREATE INDEX station_titles ON stations(search)")
        db.execSQL("CREATE INDEX station_cities ON stations(city)")
        db.execSQL("CREATE TABLE cache(key TEXT PRIMARY KEY,updated INTEGER NOT NULL,value TEXT NOT NULL)")
    }
    override fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int) {
        if(oldVersion<2) {
            trainSearchSeparators.chunked(6).forEach { group ->
                val normalized=group.fold("search") { field,char -> "replace($field,char(${char.code}),'')" }
                val contains=group.map { "instr(search,char(${it.code}))>0" }.joinToString(" OR ")
                db.execSQL("UPDATE places SET search=$normalized WHERE $contains")
                db.execSQL("UPDATE stations SET search=$normalized WHERE $contains")
            }
        }
    }

    fun key(profile:String):String {
        val name="train-key-$profile"
        return if(secrets.exists(name)) secrets.read(name).decodeToString() else ""
    }
    fun saveKey(profile:String,value:String) {
        require(value.isEmpty() || value.length<=160 && value.all { it in '!'..'~' })
        val name="train-key-$profile"
        if(value.isEmpty()) secrets.delete(name) else secrets.write(name,value.encodeToByteArray())
    }
    private fun readCache(key:String):String? = writableDatabase.run {
        delete("cache","updated<=?",arrayOf((System.currentTimeMillis()-TRAIN_CACHE_TTL).toString()))
        rawQuery("SELECT value FROM cache WHERE key=?",arrayOf(key)).use { cursor ->
            if(cursor.moveToFirst()) cursor.getString(0) else null
        }
    }
    private fun writeCache(key:String,updated:Long,value:String) {
        writableDatabase.run {
            insertWithOnConflict("cache",null,ContentValues().apply {
                put("key",key); put("updated",updated); put("value",value)
            },SQLiteDatabase.CONFLICT_REPLACE)
            execSQL("DELETE FROM cache WHERE key IN (SELECT key FROM cache WHERE key<>'catalog' ORDER BY updated DESC LIMIT -1 OFFSET 56)")
        }
    }
    fun schedule(key:String)=readCache("schedule:$key")?.let { runCatching { Json.decodeFromString<TrainScheduleCache>(it) }.getOrNull() }
    fun saveSchedule(key:String,value:TrainScheduleCache)=writeCache("schedule:$key",value.updated,Json.encodeToString(TrainScheduleCache.serializer(),value))
    fun thread(key:String)=readCache("thread:$key")?.let { runCatching { Json.decodeFromString<TrainThreadCache>(it) }.getOrNull() }
    fun saveThread(key:String,value:TrainThreadCache)=writeCache("thread:$key",value.updated,Json.encodeToString(TrainThreadCache.serializer(),value))
    fun clearSchedules() { writableDatabase.delete("cache","key<>'catalog'",null) }

    fun catalogAvailable():Boolean {
        if(readCache("catalog")!=null) return true
        writableDatabase.transaction {
            if(readCache("catalog")==null) {
                delete("stations",null,null)
                delete("places",null,null)
            }
        }
        return readCache("catalog")!=null
    }

    fun replaceCatalog(input:InputStream) {
        writableDatabase.transaction {
            delete("stations",null,null)
            delete("places",null,null)
            JsonReader(input.reader(Charsets.UTF_8)).use { reader ->
                reader.objectFields { field -> if(field=="countries") reader.arrayItems { readPlace(reader,this,0,0) } else reader.skipValue() }
                require(reader.peek()==JsonToken.END_DOCUMENT)
            }
            require(rawQuery("SELECT 1 FROM stations LIMIT 1",null).use { it.moveToFirst() })
            writeCache("catalog",System.currentTimeMillis(),"1")
        }
    }

    fun places(kind:Int,query:String,country:String,region:String):List<String> {
        val selection=when(kind) { 0 -> "1=1"; 1 -> "(?='' OR p.title=?)"; else -> "(?='' OR g.title=?) AND (?='' OR p.title=?)" }
        val args=arrayOf(kind.toString(),pattern(query))+when(kind) {
            0 -> emptyArray(); 1 -> arrayOf(country,country); else -> arrayOf(country,country,region,region)
        }
        return readableDatabase.rawQuery("""SELECT DISTINCT a.title FROM places a
            LEFT JOIN places p ON a.parent=p.id LEFT JOIN places g ON p.parent=g.id
            WHERE a.kind=? AND a.search LIKE ? ESCAPE '!' AND a.title<>'' AND $selection
            AND EXISTS (SELECT 1 FROM stations s JOIN places c ON c.id=s.city JOIN places r ON r.id=c.parent
                WHERE CASE a.kind WHEN 0 THEN r.parent WHEN 1 THEN r.id ELSE c.id END=a.id)
            ORDER BY a.title LIMIT 50""",args).use { cursor -> buildList { while(cursor.moveToNext()) add(cursor.getString(0)) } }
    }

    fun stations(query:String,country:String,region:String,city:String):List<TrainStation> = readableDatabase.rawQuery("""
        SELECT s.code,s.title,c.title,r.title,p.title FROM stations s JOIN places c ON c.id=s.city
        JOIN places r ON r.id=c.parent JOIN places p ON p.id=r.parent
        WHERE (s.search LIKE ? ESCAPE '!' OR c.search LIKE ? ESCAPE '!')
          AND (?='' OR p.title=?) AND (?='' OR r.title=?) AND (?='' OR c.title=?)
        ORDER BY s.title,c.title,s.code LIMIT 70
    """,arrayOf(pattern(query),pattern(query),country,country,region,region,city,city)).use { cursor ->
        buildList { while(cursor.moveToNext()) add(TrainStation(cursor.getString(0),cursor.getString(1),
            cursor.getString(2),cursor.getString(3),cursor.getString(4))) }
    }

    private fun pattern(value:String)=trainSearchText(value.take(160)).replace("!","!!").replace("%","!%").replace("_","!_")+"%"
    private fun readPlace(reader:JsonReader,db:SQLiteDatabase,parent:Long,kind:Int) {
        val id=db.insertOrThrow("places",null,ContentValues().apply { put("parent",parent); put("kind",kind); put("title",""); put("search","") })
        var title=""
        val children=listOf("regions","settlements","stations")[kind]
        reader.objectFields { field -> when(field) {
            "title" -> title=reader.text()
            children -> reader.arrayItems { if(kind==2) readStation(reader,db,id) else readPlace(reader,db,id,kind+1) }
            else -> reader.skipValue()
        } }
        db.update("places",ContentValues().apply { put("title",title); put("search",trainSearchText(title)) },"id=?",arrayOf(id.toString()))
    }
    private fun readStation(reader:JsonReader,db:SQLiteDatabase,city:Long) {
        var title=""; var code=""; var transport=""; var direction=""
        reader.objectFields { field -> when(field) {
            "title" -> title=reader.text()
            "transport_type" -> transport=reader.text()
            "direction" -> direction=reader.text()
            "codes" -> reader.objectFields { if(it=="yandex_code") code=reader.text() else reader.skipValue() }
            else -> reader.skipValue()
        } }
        val rail=trainSearchText(transport) in setOf("поезд","электричка","train","suburban","железнодорожный") || direction.isNotBlank()
        if(rail && TrainStation(code,title).valid()) db.insertWithOnConflict("stations",null,ContentValues().apply {
            put("code",code); put("city",city); put("title",title); put("search",trainSearchText(title))
        },SQLiteDatabase.CONFLICT_IGNORE)
    }

    private fun JsonReader.objectFields(field:(String)->Unit) {
        if(peek()!=JsonToken.BEGIN_OBJECT) { skipValue(); return }
        beginObject(); while(hasNext()) field(nextName()); endObject()
    }
    private fun JsonReader.arrayItems(item:()->Unit) {
        if(peek()!=JsonToken.BEGIN_ARRAY) { skipValue(); return }
        beginArray(); while(hasNext()) item(); endArray()
    }
    private fun JsonReader.text():String=if(peek()==JsonToken.STRING) nextString().take(160).trim() else { skipValue(); "" }
    private fun SQLiteDatabase.transaction(block:SQLiteDatabase.()->Unit) {
        beginTransaction()
        try { block(); setTransactionSuccessful() } finally { endTransaction() }
    }
}
