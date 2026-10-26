package com.snowyghost.ovenlight

import android.content.Context

/**
 * Debug builds only: the address Pilot Light registers in place of Firebase's, for the e2e,
 * which has no Firebase project. A stand-in says it's [PushAddress.available], gives an
 * address from [PushAddress.register] (22 characters of letters, digits, `_` and `-` go out as
 * `fid`, anything else as `token`), and answers [PushAddress.delete] with whether the deletion
 * went through. Passes Firebase's straight through until the e2e fills one in.
 */
object PushAddressStandIn {
    @Suppress("UNUSED_PARAMETER")
    fun address(context: Context, firebase: PushAddress): PushAddress = firebase
}
