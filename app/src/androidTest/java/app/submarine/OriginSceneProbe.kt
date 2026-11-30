package app.submarine

import android.app.NotificationManager
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import org.junit.Assume.assumeTrue

class OriginSceneProbe {
    @Test fun reportPlayerScene() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        assumeTrue(android.os.Build.MANUFACTURER.equals("vivo", ignoreCase = true))
        val scene = InstrumentationRegistry.getArguments().getString("scene") ?: "MUSIC"
        val manager = context.getSystemService(NotificationManager::class.java)
        val method = NotificationManager::class.java.getDeclaredMethod(
            "getSceneStatus", String::class.java, String::class.java
        )
        val enabled = method.invoke(manager, context.packageName, scene)
        instrumentation.sendStatus(0, Bundle().apply {
            putString("stream", "\n${context.packageName} scene=$scene enabled=$enabled\n")
        })
    }
}
