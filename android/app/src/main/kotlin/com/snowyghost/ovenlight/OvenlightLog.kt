package com.snowyghost.ovenlight

import android.util.Log

/**
 * Ovenlight's own log lines. They name apps, hosts, tailnets and invites, so only debug
 * builds write them: in a release build the system log, which bug reports and anything with
 * adb can read, gets nothing from these. The one exception is the core's stacks of a close that
 * hangs (android/core/closewatch.go), which go there in every build and carry function names,
 * source lines and the node's ID, nothing about the person.
 */
object OvenlightLog {
    const val TAG = "Ovenlight"

    fun i(line: String) {
        if (BuildConfig.DEBUG) Log.i(TAG, line)
    }

    fun w(line: String) {
        if (BuildConfig.DEBUG) Log.w(TAG, line)
    }
}
