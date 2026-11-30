package app.submarine.net

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.view.Display
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager

/** Android handles the sensor and touch blocking; only enable it for the earpiece. */
internal fun farFromEar(distance:Float,maximum:Float):Boolean =
    distance.isFinite() && maximum.isFinite() && maximum>0 && distance>=minOf(5f,maximum) && distance<=maximum

internal fun canAutoRouteVideoAudio(hasFarReading:Boolean,interactive:Boolean,screenOn:Boolean)=hasFarReading && interactive && screenOn

internal class CallProximity(context: Context,private val onUnsafe:()->Unit) {
    private val sensors=context.getSystemService(SensorManager::class.java)
    private val display=context.getSystemService(DisplayManager::class.java)
    private var readings:SensorEventListener?=null
    private var far=false
    val allowsAutomaticSpeaker:Boolean
        get()=canAutoRouteVideoAudio(started && far,power.isInteractive,display.getDisplay(Display.DEFAULT_DISPLAY)?.state==Display.STATE_ON)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val lock = if (power.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK))
        power.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "Submarine:CallProximity").apply { setReferenceCounted(false) }
        else null
    private var started = false
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refresh()
    }
    private var routeListener: AudioManager.OnCommunicationDeviceChangedListener? = null

    fun start() {
        if (started) return
        started = true
        far=false
        sensors.getDefaultSensor(Sensor.TYPE_PROXIMITY)?.let { sensor ->
            val listener=object:SensorEventListener {
                override fun onSensorChanged(event:SensorEvent) {
                    if(!started || readings!==this) return
                    far=event.accuracy!=SensorManager.SENSOR_STATUS_UNRELIABLE && farFromEar(event.values.firstOrNull() ?: Float.NaN,sensor.maximumRange)
                    if(!far) onUnsafe()
                }
                override fun onAccuracyChanged(sensor:Sensor,accuracy:Int) {
                    if(readings===this && accuracy==SensorManager.SENSOR_STATUS_UNRELIABLE) { far=false; onUnsafe() }
                }
            }
            readings=listener
            if(!sensors.registerListener(listener,sensor,SensorManager.SENSOR_DELAY_NORMAL,0,Handler(Looper.getMainLooper()))) readings=null
        }
        audio.registerAudioDeviceCallback(devices, Handler(Looper.getMainLooper()))
        if (Build.VERSION.SDK_INT >= 31) {
            val listener = AudioManager.OnCommunicationDeviceChangedListener { refresh() }
            routeListener = listener
            audio.addOnCommunicationDeviceChangedListener({ Handler(Looper.getMainLooper()).post(it) }, listener)
        }
        refresh()
    }

    @SuppressLint("WakelockTimeout") // Held only during a call on the earpiece, released on route change/end.
    fun refresh() {
        val earpiece = if (Build.VERSION.SDK_INT >= 31)
            audio.communicationDevice?.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
        else !audio.isSpeakerphoneOn && !audio.isBluetoothScoOn && !audio.isWiredHeadsetOn
        if (started && earpiece) {
            if (lock?.isHeld == false) lock.acquire()
        } else release()
    }

    private fun release() {
        if (lock?.isHeld == true) lock.release()
    }

    fun stop() {
        if (started) {
            started = false
            far=false
            readings?.let {sensors.unregisterListener(it)}
            readings=null
            audio.unregisterAudioDeviceCallback(devices)
            if (Build.VERSION.SDK_INT >= 31) routeListener?.let { audio.removeOnCommunicationDeviceChangedListener(it) }
            routeListener = null
        }
        release()
    }
}
