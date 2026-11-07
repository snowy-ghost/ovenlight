package com.snowyghost.ovenlight

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Parcelable
import android.widget.Toast

/**
 * What the share sheet's Ovenlight row opens. Any app can start it with anything, so it reads only
 * text from the intent and writes it where the picker finds it, and Ovenlight opens with nothing
 * of the sender's: only a tap in the picker sends.
 */
class ShareActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A sender's extras that don't unparcel are as good as none.
        val intake = runCatching { intake(intent) }.getOrDefault(Intake.Nothing)
        val written = intake is Intake.Text && runCatching { ShareHandoff(applicationContext).write(intake.item) }.isSuccess
        if (written) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            // Every tap on Ovenlight's row gets an answer, as the share sheet gives no other.
            val words = when (intake) {
                Intake.File -> ShareCopy.notFiles
                Intake.Nothing -> ShareCopy.noLinkOrText
                // A text that didn't write: sharing it again may.
                is Intake.Text -> ShareCopy.cantTake
            }
            Toast.makeText(applicationContext, words, Toast.LENGTH_LONG).show()
        }
        finish()
    }

    /** What a share brought: text Ovenlight takes, a file, or nothing it takes. */
    internal sealed interface Intake {
        data class Text(val item: ShareItem) : Intake
        data object File : Intake
        data object Nothing : Intake
    }

    companion object {
        /**
         * The item in a share of text; a file, whoever's it is; or nothing, for another action or
         * type or a share with nothing in it. A file's caption is no share of the file, so none is
         * taken. The clip goes unread: a text share's preview image is there.
         */
        internal fun intake(intent: Intent): Intake {
            val type = intent.type?.substringBefore(';')?.trim()
            if (intent.action != Intent.ACTION_SEND || !type.equals("text/plain", ignoreCase = true)) return Intake.Nothing
            if (intent.data != null || intent.hasExtra(Intent.EXTRA_STREAM)) return Intake.File
            val title = intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT) ?: intent.getCharSequenceExtra(Intent.EXTRA_TITLE)
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
            return ShareItem(title?.toString().orEmpty(), text?.toString().orEmpty()).takeIf { it.hasContent }?.let(Intake::Text) ?: Intake.Nothing
        }
    }
}

/** For a chooser of Ovenlight's own: a share out of Ovenlight has no reason to come back in. */
internal fun Intent.leavingOutShare(context: Context): Intent =
    putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf<Parcelable>(ComponentName(context, ShareActivity::class.java)))
