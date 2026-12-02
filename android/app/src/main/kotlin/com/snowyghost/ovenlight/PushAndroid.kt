package com.snowyghost.ovenlight

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.installations.FirebaseInstallations
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Android's notifications, for [PushRegistration] and [PushDelivery]. */
class AndroidNotices(private val context: Context) : Notices {
    private val manager = NotificationManagerCompat.from(context)

    override val enabled: Boolean get() = manager.areNotificationsEnabled()

    override fun allows(channel: String): Boolean =
        manager.getNotificationChannel(channel)?.let { it.importance != NotificationManager.IMPORTANCE_NONE } == true

    override fun channels(): Set<String> = manager.notificationChannels.map { it.id }.toSet()

    override fun makeChannel(id: String, channel: PushChannel) {
        // Again for a group already there renames it, as again for a channel does its name and line.
        manager.createNotificationChannelGroup(NotificationChannelGroup(channel.group, PushChannels.groups.getValue(channel.group)))
        manager.createNotificationChannel(
            NotificationChannel(id, channel.name, NotificationManager.IMPORTANCE_HIGH).apply {
                description = channel.description
                group = channel.group
            },
        )
    }

    override fun removeChannel(id: String) = manager.deleteNotificationChannel(id)

    override fun post(channel: String, id: String, shown: PushPresentation, tap: String?, node: String?) {
        // The tag is the tap's identity, which tells PendingIntents apart: two tags can share a hash code.
        val open = Intent(context, MainActivity::class.java).setAction(OPEN_NOTIFICATION).setIdentifier(id).apply {
            tap?.let { putExtra(SEALED, it) }
            node?.let { putExtra(NODE, it) }
        }
        show(channel, id, shown, open)
    }

    /**
     * The free month's reminder ([PilotLightReminder]), on Pilot Light's channel, made first, since
     * a buyer's phone may have none of the owner's own apps that make it: nothing shows where
     * notifications are off or the channel is blocked. A tap opens Pilot Light, once a key opens Ovenlight.
     */
    fun postReminder(title: String, body: String) {
        makeChannel(PushChannels.PILOT_LIGHT, PushChannels.pilotLight)
        if (!enabled || !allows(PushChannels.PILOT_LIGHT)) return
        val open = Intent(context, MainActivity::class.java).setAction(OPEN_NOTIFICATION).setIdentifier(PilotLightReminder.ID).putExtra(REMINDER, true)
        show(PushChannels.PILOT_LIGHT, PilotLightReminder.ID, PushPresentation(title, "", body, PushChannels.PILOT_LIGHT, quiet = false), open)
    }

    /** Takes back the free month's reminder from the shade, once Play shows its purchase no longer renews or the free month is over. */
    fun takeBackReminder() = manager.cancel(PilotLightReminder.ID, 0)

    private fun show(channel: String, id: String, shown: PushPresentation, open: Intent) {
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(lightOven.ember.toArgb())
            .setContentTitle(shown.title)
            .setContentText(shown.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(shown.body))
            .apply { if (shown.subtitle.isNotEmpty()) setSubText(shown.subtitle) }
            .setGroup(shown.thread)
            .setSilent(shown.quiet)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .build()
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
        ) {
            return
        }
        // Allowed a moment ago: one taken back since posts nothing.
        runCatching {
            manager.notify(id, 0, notification)
            if (shown.thread != PushChannels.COMPUTERS && shown.thread != PushChannels.PILOT_LIGHT) manager.notify(SUMMARY + shown.thread, 0, summary(channel, shown))
        }
    }

    /**
     * What stacks an app's notifications, as the iPhone stacks a thread: Android bundles a group
     * only once it has a summary, which sounds nothing itself and goes with its last one. A tap
     * where the system doesn't expand the group opens Ovenlight.
     */
    private fun summary(channel: String, shown: PushPresentation) = NotificationCompat.Builder(context, channel)
        .setSmallIcon(R.drawable.ic_notification)
        .setColor(lightOven.ember.toArgb())
        .apply { if (shown.subtitle.isNotEmpty()) setSubText(shown.subtitle) }
        .setGroup(shown.thread)
        .setGroupSummary(true)
        .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
        .setSilent(true)
        .setAutoCancel(true)
        .setContentIntent(PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        .build()

    override fun removeShown(thread: String) {
        manager.activeNotifications.filter { it.notification.group == thread }.forEach { manager.cancel(it.tag, it.id) }
    }

    companion object {
        /** A tapped notification's intent, which carries its sealed message (MainActivity). */
        const val OPEN_NOTIFICATION = "com.snowyghost.ovenlight.OPEN_NOTIFICATION"
        const val SEALED = "s"
        const val NODE = "n"
        /** In the free month reminder's tap, which opens Pilot Light ([reminder]). */
        const val REMINDER = "r"
        /** The tag of an app's summary, before its thread. */
        private const val SUMMARY = "summary:"

        /** A tap's sealed message, null when [intent]'s extras don't unparcel, as another app's can be made not to. */
        fun sealed(intent: Intent): String? = runCatching { intent.getStringExtra(SEALED) }.getOrNull()

        /** Whether [intent] is the free month reminder's tap, false when its extras don't unparcel. */
        fun reminder(intent: Intent): Boolean = runCatching { intent.getBooleanExtra(REMINDER, false) }.getOrDefault(false)

        /** The app node a tap's message was posted for (PushDelivery), as [sealed] reads it. */
        fun node(intent: Intent): String? = runCatching { intent.getStringExtra(NODE) }.getOrNull()
    }
}

/**
 * Firebase Cloud Messaging, which sleeps until a connector has something to send (rule 6):
 * nothing starts it at launch (FirebaseInitProvider is out of the manifest, and auto-init is
 * off), and it's started by hand from the settings the build read from the project's
 * google-services.json. With none, or on a phone without Google Play services, Ovenlight has no
 * push address, and everything else works.
 */
class FirebasePush(private val context: Context) : PushAddress {
    override val available: Boolean
        get() = options != null &&
            GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context) == ConnectionResult.SUCCESS

    /** The address a [register] call waits for, which Firebase hands the messaging service (onRegistered). */
    @Volatile
    private var waiting: CompletableDeferred<String>? = null

    override suspend fun register(): String? {
        if (start() == null) return null
        val registered = CompletableDeferred<String>().also { waiting = it }
        try {
            if (!runCatching { FirebaseMessaging.getInstance().register() }.getOrNull().succeeded()) return null
            return withTimeoutOrNull(30.seconds) { registered.await() }
        } finally {
            waiting = null
        }
    }

    /** Firebase gave the messaging service an address: false when no [register] call was waiting for it, so it's a new one. */
    fun registered(address: String): Boolean = waiting?.complete(address) == true

    override suspend fun delete(): Boolean {
        // A build without Firebase's settings never registered.
        if (options == null) return true
        if (start() == null) return false
        val unregistered = runCatching { FirebaseMessaging.getInstance().unregister() }.getOrNull().succeeded()
        return unregistered && runCatching { FirebaseInstallations.getInstance().delete() }.getOrNull().succeeded()
    }

    /**
     * Firebase, started once per process: at launch while this phone has an address (see
     * OvenlightApp), so a message that starts the process finds it, or when one is first wanted.
     */
    fun start(): FirebaseApp? {
        val options = options ?: return null
        return FirebaseApp.getApps(context).firstOrNull() ?: runCatching { FirebaseApp.initializeApp(context, options) }.getOrNull()
    }

    private val options: FirebaseOptions? by lazy {
        val fields = listOf(BuildConfig.FIREBASE_PROJECT_ID, BuildConfig.FIREBASE_APP_ID, BuildConfig.FIREBASE_API_KEY, BuildConfig.FIREBASE_SENDER_ID)
        if (fields.any { it.isEmpty() }) {
            null
        } else {
            FirebaseOptions.Builder().setProjectId(BuildConfig.FIREBASE_PROJECT_ID).setApplicationId(BuildConfig.FIREBASE_APP_ID)
                .setApiKey(BuildConfig.FIREBASE_API_KEY).setGcmSenderId(BuildConfig.FIREBASE_SENDER_ID).build()
        }
    }
}

/** The task finished without an error; false for none. */
private suspend fun Task<*>?.succeeded(): Boolean = this != null && suspendCancellableCoroutine { done ->
    addOnCompleteListener { task -> done.resume(task.isSuccessful) }
}

/**
 * Firebase's messages: data messages only, so Google draws nothing it can read. Each runs on
 * Firebase's own thread, which waits until it's done, inside the time Android gives one.
 */
// onRegistered replaces onNewToken in Firebase Messaging 26, under register() (see FirebasePush).
@SuppressLint("MissingFirebaseInstanceTokenRefresh")
class OvenlightMessagingService : FirebaseMessagingService() {
    /** Every intent Firebase hands the service: a message Firebase would draw itself goes no further (see [drawnByFirebase]). */
    override fun handleIntent(intent: Intent) {
        if (drawnByFirebase(intent)) return
        super.handleIntent(intent)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val data = message.data
        // Inside the 10 seconds Firebase gives a message: a wake hands longer work to a job.
        runBlocking { withTimeoutOrNull(9.seconds) { withContext(Dispatchers.Main) { OvenlightApp.model.pushReceived(data) } } }
    }

    /** Firebase's address, after each register() and whenever Firebase replaces it. */
    override fun onRegistered(token: String) {
        runBlocking { withContext(Dispatchers.Main) { OvenlightApp.model.pushRegistered(token) } }
    }

    companion object {
        /**
         * A notification message, which Firebase would draw itself from the plaintext it carries,
         * as Ovenlight's notification, past its code. The relay sends data messages only, so one
         * of these comes from someone else who holds the Firebase project's credentials.
         */
        fun drawnByFirebase(intent: Intent): Boolean =
            intent.extras?.let { it.getString("gcm.n.e") == "1" || it.getString("gcm.notification.e") == "1" } == true
    }
}

/**
 * Android blocked or allowed Ovenlight's notifications, or one of its channels: each app
 * registers again, so its connector sends what will show. Android sends these only to the app
 * itself.
 */
class NotificationSettingsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED, NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED ->
                OvenlightApp.model.notificationsChanged()
        }
    }
}
