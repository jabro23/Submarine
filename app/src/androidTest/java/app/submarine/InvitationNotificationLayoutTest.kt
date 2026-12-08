package app.submarine

import android.content.res.Configuration
import android.view.View
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertTrue
import org.junit.Test

class InvitationNotificationLayoutTest {
    @Test fun actionsAreOrderedAndLegibleInBothThemes() {
        val instrumentation=InstrumentationRegistry.getInstrumentation()
        val app=instrumentation.targetContext
        instrumentation.runOnMainSync {
            for(mode in listOf(Configuration.UI_MODE_NIGHT_NO,Configuration.UI_MODE_NIGHT_YES)) {
                val config=Configuration(app.resources.configuration).apply {
                    uiMode=(uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
                }
                val context=app.createConfigurationContext(config)
                val view=RemoteViews(app.packageName,R.layout.notification_group_invite).apply(context,FrameLayout(context))
                view.measure(View.MeasureSpec.makeMeasureSpec(800,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(800,View.MeasureSpec.AT_MOST))
                view.layout(0,0,view.measuredWidth,view.measuredHeight)
                assertTrue(view.findViewById<View>(R.id.invitation_open).bottom <=
                    view.findViewById<View>(R.id.invitation_actions).top)
                for((id,fill) in listOf(R.id.invitation_open to R.color.invitation_open_fill,
                    R.id.invitation_accept to R.color.invitation_accept_fill,
                    R.id.invitation_decline to R.color.invitation_decline_fill)) {
                    val button=view.findViewById<TextView>(id)
                    assertTrue("Unreadable notification action: ${button.text}",
                        ColorUtils.calculateContrast(button.currentTextColor,context.getColor(fill))>=4.5)
                }
            }
        }
    }
}
