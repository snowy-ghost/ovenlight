package com.snowyghost.ovenlight

import android.content.Context

/** Release builds take Play's billing as it is: see src/debug. */
object PlayBillingStandIn {
    @Suppress("UNUSED_PARAMETER")
    fun billing(context: Context, play: Billing): Billing = play
}
