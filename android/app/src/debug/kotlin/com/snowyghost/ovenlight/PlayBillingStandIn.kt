package com.snowyghost.ovenlight

import android.content.Context
import android.util.Log

/**
 * Debug builds only: a purchase Play Billing holds, for the e2e, whose emulator has no Play Store.
 * Given DebugLaunch's playPurchase and playOrder extras, [Billing.purchases] answers one Pilot
 * Light purchase with that token and order, bought, acknowledged and renewing, and
 * [Billing.acknowledge] takes its token at once. Given playPurchaseGone, it answers none, as Play
 * does once a refund lands. Each answer logs "debugBilling: holds one" or "debugBilling: holds
 * none" under OvenlightLab, never the token or the order. The token is made up, so it counts only
 * at a fake Play Developer API, behind the local relay. plans() and buy() are always Play's, and
 * without either extra so is everything.
 */
object PlayBillingStandIn {
    const val KEY = "debug.playPurchase"
    const val ORDER_KEY = "debug.playOrder"

    fun billing(context: Context, play: Billing): Billing {
        val preferences = PreferencesStore(context)
        return object : Billing by play {
            override suspend fun purchases(): PlayPurchases {
                val token = preferences.getString(KEY) ?: return play.purchases()
                if (token.isEmpty()) {
                    Log.i("OvenlightLab", "debugBilling: holds none")
                    return PlayPurchases.Found(emptyList())
                }
                Log.i("OvenlightLab", "debugBilling: holds one")
                val bought = PlayPurchase(token, listOf(PilotLightStore.PRODUCT), PlayPurchase.State.Purchased, acknowledged = true, autoRenewing = true, order = preferences.getString(ORDER_KEY))
                return PlayPurchases.Found(listOf(bought))
            }

            override suspend fun acknowledge(token: String): Boolean = token == preferences.getString(KEY) || play.acknowledge(token)
        }
    }
}
