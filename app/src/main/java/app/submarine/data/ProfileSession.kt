package app.submarine.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Explicit sign-out suspends this profile's session while keeping its encrypted vault. */
internal class ProfileSession(context:Context) {
    private val preferences=context.getSharedPreferences("profile-session",Context.MODE_PRIVATE)
    private val suspended=MutableStateFlow(preferences.getBoolean("signed-out",false))
    val signedOut=suspended.asStateFlow()

    fun setSignedOut(value:Boolean) {
        preferences.edit().putBoolean("signed-out",value).apply()
        suspended.value=value
    }
}
