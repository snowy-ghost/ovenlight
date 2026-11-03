package com.snowyghost.ovenlight

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Debug builds only: a data message handed to Ovenlight the way Firebase hands one to
 * OvenlightMessagingService, for the e2e, with no Firebase project:
 *
 *   adb shell am broadcast -n com.snowyghost.ovenlight/.DebugPushReceiver --es s <sealed>
 *   adb shell am broadcast -n com.snowyghost.ovenlight/.DebugPushReceiver --es w 1 [--es r <record>]
 *   adb shell am broadcast -n com.snowyghost.ovenlight/.DebugPushReceiver --es ovenlight-claim <challenge>
 *
 * Logs "debugPush: done" under OvenlightLab once it has run.
 */
class DebugPushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val data = listOf("s", "w", "r", PushRegistration.CLAIM_FIELD).mapNotNull { key -> intent.getStringExtra(key)?.let { key to it } }.toMap()
        val result = goAsync()
        val model = OvenlightApp.model
        model.scope.launch {
            try {
                withTimeoutOrNull(18_000) { model.pushReceived(data) }
                Log.i("OvenlightLab", "debugPush: done")
            } finally {
                result.finish()
            }
        }
    }
}
