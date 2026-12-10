package app.submarine

import android.app.Notification
import android.app.NotificationManager
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.core.TrainReminderSettings
import app.submarine.core.newId
import org.junit.Assert.*
import org.junit.Test

class TrainReminderTest {
    @Test fun countdownStaysActiveInBackgroundAlertsAndCanBeStopped() {
        val context=InstrumentationRegistry.getInstrumentation().targetContext
        val manager=context.getSystemService(NotificationManager::class.java)
        assertTrue("The test APK needs Android notification permission",TrainReminders.canNotify(context))
        val first=TrackedTrain(newId(),"fixture","Reminder fixture","Synthetic route",
            0L,TrainReminderSettings(setOf(5),sound=false,vibration=false))
        val second=first.copy(id=newId(),departure=0L,settings=TrainReminderSettings(emptySet(),sound=false,vibration=false))
        fun await(label:String,predicate:()->Boolean) {
            val until=SystemClock.elapsedRealtime()+12_000
            while(SystemClock.elapsedRealtime()<until) {
                if(predicate()) return
                SystemClock.sleep(120)
            }
            fail(label)
        }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val tracking=first.copy(departure=System.currentTimeMillis()+307_000L)
                assertTrue(TrainReminders.track(context,tracking))
                await("Countdown service did not start") {
                    manager.activeNotifications.any { entry ->
                        val notification=entry.notification
                        notification.flags and Notification.FLAG_FOREGROUND_SERVICE!=0 && notification.`when`==tracking.departure &&
                            notification.extras.getBoolean(Notification.EXTRA_CHRONOMETER_COUNT_DOWN)
                    }
                }
                scenario.moveToState(Lifecycle.State.CREATED)
                await("No departure alert arrived while the activity was in the background") {
                    manager.activeNotifications.any { it.tag=="train-departure/${first.id}" }
                }
                TrainReminders.cancel(context,first.id)
                await("The cancelled countdown is still visible") {
                    manager.activeNotifications.none { it.notification.`when`==tracking.departure || it.tag=="train-departure/${first.id}" }
                }
                scenario.moveToState(Lifecycle.State.RESUMED)
                val departing=second.copy(departure=System.currentTimeMillis()+3_500L)
                assertTrue(TrainReminders.track(context,departing))
                await("The short countdown was not posted") { manager.activeNotifications.any { it.notification.`when`==departing.departure } }
                await("The countdown did not stop at departure") { TrainReminders.active.value.none { it.id==departing.id } }
            }
        } finally {
            TrainReminders.cancel(context,first.id)
            TrainReminders.cancel(context,second.id)
        }
    }
}
