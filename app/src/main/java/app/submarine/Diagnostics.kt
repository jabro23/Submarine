package app.submarine

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow

/** Opt-in local technical logs only. Never log tokens, keys, message bodies or invitation URLs. */
object Diagnostics {
    val enabled = MutableStateFlow(false)
    fun load(context: Context) { enabled.value = context.getSharedPreferences("diagnostics",Context.MODE_PRIVATE).getBoolean("enabled",false) }
    fun setEnabled(context: Context,value: Boolean) { context.getSharedPreferences("diagnostics",Context.MODE_PRIVATE).edit().putBoolean("enabled",value).apply(); enabled.value = value }
    inline fun info(message: ()->String) { if(enabled.value) android.util.Log.i("SubmarineTransport",message()) }
    inline fun warning(message: ()->String) { if(enabled.value) android.util.Log.w("SubmarineTransport",message()) }
}
