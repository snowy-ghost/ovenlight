package com.snowyghost.ovenlight

import android.content.Context
import android.content.Intent
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.core.net.toUri
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Ovenlight's own question about a rating, at a moment of success: back on the launcher from an
 * app that opened, once this phone has opened apps on three different days, at most once per
 * version. It keeps only that day count and the version it last asked in, in this phone's
 * settings, which never leave it.
 */
class RatingPrompt(private val store: KeyValueStore, private val version: String, private val today: () -> Long) {
    /** Where the person is when an app closes. */
    enum class Place { Launcher, OverAnError, Welcome }

    /** This is Ovenlight's first launch on this phone. */
    private val firstLaunch = !store.getBoolean(LAUNCHED_KEY).also { store.putBoolean(LAUNCHED_KEY, true) }

    private val mutableShown = MutableStateFlow(false)
    val shown: StateFlow<Boolean> = mutableShown

    /**
     * An app closed, leaving the person at [place]: one that opened counts today, wherever it
     * leaves them. Asking counts for this version whatever the answer.
     */
    fun appClosed(place: Place) {
        val day = today().toInt()
        if (place != Place.OverAnError && store.getInt(LAST_DAY_KEY, -1) != day) {
            store.putInt(LAST_DAY_KEY, day)
            store.putInt(DAYS_KEY, store.getInt(DAYS_KEY, 0) + 1)
        }
        if (!due(store.getInt(DAYS_KEY, 0), version, store.getString(ASKED_KEY), firstLaunch, place)) return
        store.putString(ASKED_KEY, version)
        mutableShown.value = true
    }

    fun answered() {
        mutableShown.value = false
    }

    companion object {
        const val DAYS = 3
        const val DAYS_KEY = "rating.daysWithAnApp"
        const val LAST_DAY_KEY = "rating.lastDayWithAnApp"
        const val ASKED_KEY = "rating.askedInVersion"
        const val LAUNCHED_KEY = "rating.launched"

        fun due(days: Int, version: String, askedIn: String?, firstLaunch: Boolean, place: Place): Boolean =
            place == Place.Launcher && !firstLaunch && days >= DAYS && askedIn != version
    }
}

/**
 * The ways out of an open app. Back to the launcher may ask for a rating (see [RatingPrompt]).
 * Leaving the app's owner never does, since the app goes, and the launcher may become the welcome.
 */
class AppExits(private val close: () -> Unit, private val opened: () -> Boolean, private val backOnLauncher: (opened: Boolean) -> Unit) {
    fun home() {
        backOnLauncher(opened())
        close()
    }

    fun leaving() = close()
}

/** Ovenlight's page on Google Play, in the Play Store app, or on the web where there's none, in a task of its own. */
object StorePage {
    const val MARKET = "market://details?id=com.snowyghost.ovenlight"
    const val WEB = "https://play.google.com/store/apps/details?id=com.snowyghost.ovenlight"

    fun open(context: Context): Boolean = listOf(MARKET, WEB).any { context.startOrFalse(Intent(Intent.ACTION_VIEW, it.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/** The rating prompt's question, with no question about how the person feels first (Play's policy). */
@Composable
fun RatingDialog(answered: () -> Unit) {
    val context = LocalContext.current
    CoversPage()
    AlertDialog(
        onDismissRequest = answered,
        title = { Text(stringResource(R.string.rate_ovenlight)) },
        text = { DialogText(stringResource(R.string.rating_prompt_body)) },
        confirmButton = {
            TextButton(onClick = {
                answered()
                StorePage.open(context)
            }) { Text(stringResource(R.string.rating_prompt_rate)) }
        },
        dismissButton = { TextButton(onClick = answered) { Text(stringResource(R.string.not_now)) } },
    )
}
