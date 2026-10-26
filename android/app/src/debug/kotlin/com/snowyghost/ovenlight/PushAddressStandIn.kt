package com.snowyghost.ovenlight

import android.content.Context
import android.util.Log

/**
 * Debug builds only: the address Pilot Light registers in place of Firebase's, for the e2e,
 * which has no Firebase project. Given DebugLaunch's pushAddress extra, a stand-in says it's
 * [PushAddress.available], gives that value from [PushAddress.register] (22 characters of
 * letters, digits, `_` and `-` go out as `fid`, anything else as `token`), and answers
 * [PushAddress.delete] at once, logging "debugPush: registration deleted" under OvenlightLab.
 * Without the extra, Firebase's straight through.
 */
object PushAddressStandIn {
    const val KEY = "debug.pushAddress"

    fun address(context: Context, firebase: PushAddress): PushAddress {
        val preferences = PreferencesStore(context)
        return object : PushAddress {
            private val standIn: String? get() = preferences.getString(KEY)

            override val available: Boolean get() = standIn != null || firebase.available

            override suspend fun register(): String? = standIn ?: firebase.register()

            override suspend fun delete(): Boolean {
                if (standIn == null) return firebase.delete()
                Log.i("OvenlightLab", "debugPush: registration deleted")
                return true
            }
        }
    }
}
