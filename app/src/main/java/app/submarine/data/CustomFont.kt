package app.submarine.data

import android.content.Context
import app.submarine.core.validId
import java.io.File

internal fun customFontFile(context: Context, style: String): File? {
    val id = style.removePrefix("custom:")
    if (id == style || !validId(id)) return null
    return File(File(context.filesDir, "fonts"), id)
}
