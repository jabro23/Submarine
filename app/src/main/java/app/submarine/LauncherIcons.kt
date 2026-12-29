package app.submarine

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.flow.MutableSharedFlow

internal object LauncherIcons {
    val changes=MutableSharedFlow<Unit>(extraBufferCapacity=1)

    private fun component(context:Context,name:String)=ComponentName(context,"app.submarine.$name")

    fun usesPixel(context:Context):Boolean =
        context.packageManager.getComponentEnabledSetting(component(context,"LauncherPixel"))==
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED

    fun notificationIcon(context:Context):Int =
        if(usesPixel(context)) R.drawable.ic_notification_submarine_pixel else R.drawable.ic_notification_submarine

    fun setPixel(context:Context,pixel:Boolean) {
        val selected=component(context,if(pixel) "LauncherPixel" else "LauncherRounded")
        val other=component(context,if(pixel) "LauncherRounded" else "LauncherPixel")
        val manager=context.packageManager
        val flags=PackageManager.DONT_KILL_APP
        val enabled=PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        val disabled=PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        if(Build.VERSION.SDK_INT>=33) {
            manager.setComponentEnabledSettings(listOf(
                PackageManager.ComponentEnabledSetting(selected,enabled,flags),
                PackageManager.ComponentEnabledSetting(other,disabled,flags)
            ))
        } else {
            manager.setComponentEnabledSetting(selected,enabled,flags)
            manager.setComponentEnabledSetting(other,disabled,flags)
        }
        changes.tryEmit(Unit)
        MessageNotifications.updateBadge(context)
    }
}
