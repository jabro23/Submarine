package app.submarine

import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

internal object PushPlatform {
    fun initialize(app:SubmarineApp) {
        if(FirebaseApp.getApps(app).isEmpty()) FirebaseApp.initializeApp(app,FirebaseOptions.Builder()
            .setApplicationId(BuildConfig.FIREBASE_APP_ID).setApiKey(BuildConfig.FIREBASE_API_KEY)
            .setProjectId(BuildConfig.FIREBASE_PROJECT_ID).setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID).build())
    }

    fun requestToken(app:SubmarineApp) {
        FirebaseMessaging.getInstance().token.addOnSuccessListener(app.push::tokenChanged)
            .addOnFailureListener { app.push.tokenUnavailable() }
    }
}

class SubmarineFirebaseService:FirebaseMessagingService() {
    override fun onNewToken(token:String) { (application as SubmarineApp).push.tokenChanged(token) }
    override fun onMessageReceived(message:RemoteMessage) {
        val notice=PushWake.parse(message.data) ?: return
        (application as SubmarineApp).push.receive(notice,message.priority==RemoteMessage.PRIORITY_HIGH)
    }
}
