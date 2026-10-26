package com.snowyghost.ovenlight

import android.content.Context

/** Release builds take Firebase's address as it is: see src/debug. */
object PushAddressStandIn {
    @Suppress("UNUSED_PARAMETER")
    fun address(context: Context, firebase: PushAddress): PushAddress = firebase
}
