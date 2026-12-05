package app.submarine.net

import app.submarine.core.MacroFailure
import app.submarine.core.MacroProblem
import app.submarine.core.macroRequire
import app.submarine.core.validMacroFilename
import kotlinx.coroutines.CancellationException

/** app:/ already denotes the configured OAuth application's folder. */
internal suspend fun <T> loadAqwaDownloadLink(file:String,request:suspend (String)->T):T {
    macroRequire(validMacroFilename(file),MacroProblem.SOURCE_FILE)
    return try { request("app:/$file") }
    catch(e:DiskHttpException) {
        if(e.status!=404) throw e
        request("app:/Aqwa/$file")
    }
}

internal suspend fun <T> macroDiskRequest(stage:String,request:suspend ()->T):T = try {
    request()
} catch(e:CancellationException) { throw e }
catch(e:MacroFailure) { throw e }
catch(e:DiskHttpException) {
    throw MacroFailure(when(e.status) {
        401 -> MacroProblem.AUTHORIZATION
        403 -> MacroProblem.ACCESS_DENIED
        404 -> MacroProblem.FILE_NOT_FOUND
        429 -> MacroProblem.RATE_LIMIT
        else -> MacroProblem.SERVER
    },stage,e.status)
} catch(_:java.io.IOException) { throw MacroFailure(MacroProblem.NETWORK,stage) }
catch(_:Exception) { throw MacroFailure(MacroProblem.SERVER,stage) }
