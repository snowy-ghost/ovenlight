package com.snowyghost.ovenlight

import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Parcelable
import android.widget.Toast
import androidx.core.content.IntentCompat

/**
 * What the share sheet's Ovenlight row opens. Any app can start it with anything, so it reads only
 * text from the intent and writes it where the picker finds it, and Ovenlight opens with nothing
 * of the sender's: only a tap in the picker sends.
 */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A sender's extras that don't unparcel are as good as none.
        val item = runCatching { intake(intent, packageName) }.getOrNull()
        val written = item != null && runCatching { ShareHandoff(applicationContext).write(item) }.isSuccess
        if (written) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            Toast.makeText(applicationContext, if (item == null) ShareCopy.notFiles else ShareCopy.cantTake, Toast.LENGTH_LONG).show()
        }
        finish()
    }

    companion object {
        /** The item in a share of text, or null for anything else: another action or type, nothing in it, or a file of Ovenlight's or anyone's by path. */
        internal fun intake(intent: Intent, packageName: String): ShareItem? {
            if (intent.action != Intent.ACTION_SEND || intent.type?.startsWith("text/", ignoreCase = true) != true) return null
            val named = listOfNotNull(intent.data, IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)) +
                intent.clipData.uris()
            if (named.any { refused(it, packageName) }) return null
            val title = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT) ?: intent.getCharSequenceExtra(Intent.EXTRA_TITLE)
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
            return ShareItem(title?.toString().orEmpty(), text?.toString().orEmpty()).takeUnless { it.isEmpty }
        }

        private fun ClipData?.uris(): List<Uri> = this?.let { clip -> (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri } }.orEmpty()

        /** Nothing here opens these: a share naming one is someone's attempt to have Ovenlight read its own files. */
        private fun refused(uri: Uri, packageName: String): Boolean =
            uri.scheme.equals("file", ignoreCase = true) || uri.authority in setOf("$packageName.captures", "$packageName.downloads")
    }
}

/** For a chooser of Ovenlight's own: a share out of Ovenlight has no reason to come back in. */
internal fun Intent.leavingOutShare(context: Context): Intent =
    putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf<Parcelable>(ComponentName(context, ShareActivity::class.java)))
