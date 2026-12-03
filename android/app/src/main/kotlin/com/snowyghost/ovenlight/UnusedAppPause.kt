package com.snowyghost.ovenlight

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.PackageManagerCompat
import androidx.core.content.UnusedAppRestrictionsConstants

/**
 * Android's pause for apps left unopened for a few months, from Android 12: a paused Ovenlight
 * gets no Firebase message, notifications and offline alerts included. Settings and the Pilot
 * Light page say so while one would be missed, with the button to Android's page for it.
 */
object UnusedAppPause {
    const val TURN_OFF = "Open App info"

    /**
     * Android would pause Ovenlight: only Android 12's status, whose pause stops Firebase's
     * messages. Android 11's, and the backport to Android 10, only reset permissions, which no
     * notification needs before Android 13. Turned off, unknown or not offered, nothing shows.
     */
    fun shows(status: Int) = status == UnusedAppRestrictionsConstants.API_31

    enum class Line(private val misses: String) {
        Owner("notifications and offline alerts"),
        Guest("notifications"),
        ;

        /** It names no switch: Android versions and phone makers each name it their own way. */
        fun text() =
            "If Ovenlight goes unopened for a few months, Android may stop its $misses. To keep them coming, find the setting for unused apps in Ovenlight’s App info and turn it off."
    }

    /**
     * Which line says it: the owner's while Pilot Light covers them, else the guest's while some
     * app's notifications show ([PushRegistration.showsSwitch], [PushRegistration.alerts]), which
     * come only through Pilot Light's push. None while Android blocks Ovenlight's notifications,
     * whose fix comes first.
     */
    fun line(paused: Boolean, pilotLightOn: Boolean, notificationsOff: Boolean, appNotificationsShow: Boolean): Line? = when {
        !paused || notificationsOff -> null
        pilotLightOn -> Line.Owner
        appNotificationsShow -> Line.Guest
        else -> null
    }

    /**
     * Asks Android from Android 12, since no earlier answer shows and Android 10's would bind Google
     * Play's service, and hands [shows]'s answer to [answer] on the main thread. Before Android 12, or
     * when the ask throws, [answer] gets false at once, on the calling thread. Android works out its
     * answer on the calling thread, with calls to the package manager, so call it off the main one.
     */
    fun read(context: Context, answer: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return answer(false)
        val status = systemCall("read the unused app pause", null) { PackageManagerCompat.getUnusedAppRestrictionsStatus(context) } ?: return answer(false)
        status.addListener({ answer(shows(runCatching { status.get() }.getOrDefault(UnusedAppRestrictionsConstants.ERROR))) }, ContextCompat.getMainExecutor(context))
    }

    /** Android's page for the pause, Ovenlight's App info from Android 12, through [launcher]: nothing when no screen takes it. */
    fun open(context: Context, launcher: ActivityResultLauncher<Intent>) {
        systemCall("open the unused app pause", Unit) { launcher.launch(IntentCompat.createManageUnusedAppRestrictionsIntent(context, context.packageName)) }
    }

    /**
     * [open], for a result, as androidx's IntentCompat asks of this intent. The return to the front
     * reads the pause again (AppModel's didBecomeActive), so the result goes unused.
     */
    @Composable
    fun rememberTurnOff(): () -> Unit {
        val context = LocalContext.current
        val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {}
        return { open(context, launcher) }
    }
}

/** [line] below the button that opens Android's page for the pause, in a group as Pilot Light's blocked notifications are. */
@Composable
internal fun UnusedAppPauseGroup(line: String, turnOff: () -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    // Where rows keep an icon column, as on Settings, the gear Android itself shows for App info fills it.
    val leading: (@Composable () -> Unit)? = if (LocalIconColumn.current) { { Icon(painterResource(R.drawable.ic_settings), contentDescription = null, tint = primary) } } else null
    SettingsGroup(footer = { Footer(line) }) {
        row { shape -> SettingsRow(shape, UnusedAppPause.TURN_OFF, color = primary, leading = leading, onClick = turnOff) }
    }
}
