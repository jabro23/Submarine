package app.submarine.net

// shareLarge has used this root-level name since its first release.
internal val sharedName=Regex("""submarine-share-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}-([\p{L}\p{N}._-]*)""")

internal data class SharedDiskFile(val key:String,val title:String,val size:Long,val created:Long)
internal data class SharedDiskListing(val folder:String,val files:List<SharedDiskFile>)

internal suspend fun DiskApi.sharedFiles():SharedDiskListing {
    val files=linkedMapOf<String,SharedDiskFile>()
    var offset=0
    var folder=""
    do {
        val page=api("GET","/resources",mapOf("path" to "app:/","limit" to "100","offset" to offset.toString(),"sort" to "name",
            "fields" to "resource_id,_embedded.items.name,_embedded.items.type,_embedded.items.size,_embedded.items.created,_embedded.total"))
        val id=page.getString("resource_id")
        check(id.isNotBlank() && (offset==0 || id==folder)) { "Аккаунт Диска изменился. Обновите список." }
        folder=id
        val directory=page.getJSONObject("_embedded")
        val entries=directory.getJSONArray("items")
        for(i in 0 until entries.length()) {
            val item=entries.getJSONObject(i)
            if(item.optString("type")!="file") continue
            val name=item.getString("name")
            val match=sharedName.matchEntire(name) ?: continue
            val created=runCatching { java.time.OffsetDateTime.parse(item.getString("created")).toInstant().toEpochMilli() }.getOrNull() ?: 0L
            files[name]=SharedDiskFile(name,match.groupValues[1].ifBlank { "Файл" },item.optLong("size"),created)
        }
        offset+=entries.length()
    } while(entries.length()>0 && offset<directory.getInt("total"))
    return SharedDiskListing(folder,files.values.sortedByDescending { it.created })
}

internal fun SharedDiskFile.expired(days:Int,now:Long)=days in listOf(1,3,7,30) && created>0 && created<=now-days*86_400_000L
