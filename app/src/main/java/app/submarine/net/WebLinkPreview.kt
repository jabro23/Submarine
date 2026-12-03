package app.submarine.net

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetAddress

import java.net.Socket
import java.net.SocketException
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocketFactory

internal const val LINK_PREVIEW_MIME="application/x-submarine-link-preview"
private val absoluteLink=Regex("""https?://[^\s<>"']+""",RegexOption.IGNORE_CASE)
internal fun firstWebLink(text:String):String? {
    val raw=absoluteLink.find(text)?.value?.trimEnd('.',',',';',':','!','?',']','»') ?: return null
    val link=if(raw.endsWith(')') && raw.count {it==')'}>raw.count {it=='('}) raw.dropLast(1) else raw
    return link.takeIf { it.length<=4096 && runCatching { URL(it).let { u -> u.host.isNotBlank() && u.userInfo==null } }.getOrDefault(false) }
}

private data class Page(val location:URL,val type:String,val bytes:ByteArray)

/** Scope every TLS connection for a preview to the addresses checked for this redirect. */
private class PreviewTls(private val delegate:SSLSocketFactory,private val addresses:Set<InetAddress>):SSLSocketFactory() {
    override fun getDefaultCipherSuites()=delegate.defaultCipherSuites
    override fun getSupportedCipherSuites()=delegate.supportedCipherSuites
    private fun unchecked():Nothing=throw SocketException("Адрес превью не подтверждён")
    override fun createSocket(socket:Socket,host:String,port:Int,autoClose:Boolean):Socket {
        if(!socket.isConnected || socket.inetAddress !in addresses) unchecked()
        return delegate.createSocket(socket,host,port,autoClose)
    }
    override fun createSocket():Socket=unchecked()
    override fun createSocket(host:String,port:Int):Socket=unchecked()
    override fun createSocket(host:String,port:Int,local:InetAddress,localPort:Int):Socket=unchecked()
    override fun createSocket(host:InetAddress,port:Int):Socket=unchecked()
    override fun createSocket(host:InetAddress,port:Int,local:InetAddress,localPort:Int):Socket=unchecked()
}
private fun fetch(url:URL,limit:Int,deadline:Long):Page? {
    var current=url
    repeat(4) {
        val budget=(deadline-android.os.SystemClock.elapsedRealtime()).coerceAtMost(2200).toInt()
        if(budget<=0 || current.protocol!="https" || current.port !in listOf(-1,443) || current.userInfo!=null) return null
        val addresses=InetAddress.getAllByName(current.host)
        if(addresses.isEmpty() || addresses.any { a -> a.isAnyLocalAddress || a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress || a.isMulticastAddress || (a.address.size==16 && (a.address[0].toInt() and 0xfe)==0xfc) }) return null
        val connection=current.openConnection() as HttpsURLConnection
        try {
            connection.sslSocketFactory=PreviewTls(connection.sslSocketFactory,addresses.toSet())
            connection.instanceFollowRedirects=false
            connection.connectTimeout=budget
            connection.readTimeout=budget
            connection.setRequestProperty("User-Agent","Submarine-LinkPreview/1")
            val status=connection.responseCode
            if(status in 300..399) { current=URL(current,connection.getHeaderField("Location") ?: return null); return@repeat }
            if(status !in 200..299) return null
            val bytes=connection.inputStream.use { input ->
                val out=ByteArrayOutputStream()
                val buffer=ByteArray(8192)
                while(out.size()<limit && android.os.SystemClock.elapsedRealtime()<deadline) {
                    val n=input.read(buffer,0,minOf(buffer.size,limit-out.size()))
                    if(n<0) break
                    out.write(buffer,0,n)
                }
                out.toByteArray()
            }
            return Page(current,connection.contentType.orEmpty(),bytes)
        } finally { connection.disconnect() }
    }
    return null
}

private val metaTag=Regex("""<meta\b[^>]{1,4096}>""",RegexOption.IGNORE_CASE)
private val attr=Regex("""\b([\w:-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""")
private val titleTag=Regex("""<title\b[^>]*>([\s\S]{1,2048}?)</title\s*>""",RegexOption.IGNORE_CASE)
internal fun pageInfo(html:String):Pair<String,String> {
    val tags=mutableMapOf<String,String>()
    for(tag in metaTag.findAll(html)) {
        val attrs=attr.findAll(tag.value).associate { it.groupValues[1].lowercase() to it.groupValues.drop(2).firstOrNull(String::isNotEmpty).orEmpty() }
        val name=(attrs["property"] ?: attrs["name"])?.lowercase() ?: continue
        attrs["content"]?.let { tags.putIfAbsent(name,it) }
    }
    return (tags["og:title"] ?: tags["twitter:title"] ?: titleTag.find(html)?.groupValues?.get(1).orEmpty()) to
        (tags["og:image:secure_url"] ?: tags["og:image"] ?: tags["twitter:image"].orEmpty())
}

internal fun smallLinkBitmap(bytes:ByteArray,maxDimension:Int=320):Bitmap? {
    if(bytes.size>512*1024) return null
    val opts=BitmapFactory.Options().apply { inJustDecodeBounds=true }
    BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
    if(opts.outWidth !in 1..32_768 || opts.outHeight !in 1..32_768) return null
    opts.inJustDecodeBounds=false
    while(maxOf(opts.outWidth,opts.outHeight)/opts.inSampleSize.coerceAtLeast(1)>maxDimension) opts.inSampleSize=opts.inSampleSize.coerceAtLeast(1)*2
    return BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
}

internal suspend fun makeLinkPreview(link:String):ByteArray?=withContext(Dispatchers.IO) {
    try {
        val url=URL(link)
        val deadline=android.os.SystemClock.elapsedRealtime()+4000
        val page=fetch(url,128*1024,deadline) ?: return@withContext null
        if(!page.type.contains("html",true)) return@withContext null
        val charset=Regex("""charset=["']?([\w-]+)""",RegexOption.IGNORE_CASE).find(page.type)?.groupValues?.get(1)
        val html=page.bytes.toString(runCatching { charset(charset ?: "UTF-8") }.getOrDefault(Charsets.UTF_8))
        val (title,image)=pageInfo(html)
        fun clean(s:String)=android.text.Html.fromHtml(s,android.text.Html.FROM_HTML_MODE_LEGACY).toString().trim()
        val payload=JSONObject().put("url",link).put("title",clean(title).take(180).ifBlank {url.host})
        if(image.isNotBlank()) {
            val bitmap=runCatching { fetch(URL(page.location,clean(image)),512*1024,deadline)?.bytes?.let { smallLinkBitmap(it) } }.getOrNull()
            bitmap?.let { try {
                val out=ByteArrayOutputStream()
                if(it.compress(Bitmap.CompressFormat.JPEG,70,out) && out.size()<=64*1024) payload.put("thumbnail",Base64.encodeToString(out.toByteArray(),Base64.NO_WRAP))
            } finally { it.recycle() } }
        }
        payload.toString().toByteArray()
    } catch(e:CancellationException) {throw e} catch(_:Exception) {null}
}
