package com.snowyghost.ovenlight

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/** Set up my computer's words, and the handoff's, in Android's sentence case (SetUpComputerSheet on iPhone). */
object SetUpComputer {
    const val send = "Send to my computer"
    const val copyAddress = "Copy address"
    const val copyCommand = "Copy command"
    const val copied = "Copied"

    /** The address's subject, where the share target has one, as an email. */
    const val subject = "Set up Ovenlight"

    /** [text] through the Android Sharesheet, so it can go to that computer. */
    fun send(context: Context, text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        if (text.startsWith("https://")) send.putExtra(Intent.EXTRA_SUBJECT, subject)
        context.startOrFalse(Intent.createChooser(send, null).leavingOutShare(context).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/**
 * Something to open or run on a computer, handed across from the phone: the text, large and
 * selectable, then Send to my computer and Copy. An https address shows without its scheme on
 * one line, shrinking rather than breaking inside a word; anything else is a command, in
 * monospace. Below Android 13, a copy says so in [snackbars]; from 13 the system confirms it,
 * and says it to TalkBack, itself.
 */
@Composable
fun ComputerHandoff(text: String, snackbars: SnackbarHostState) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val address = text.startsWith("https://")
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SelectionContainer {
            if (address) {
                val style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.SemiBold)
                Text(
                    text.removePrefix("https://"), style = style, maxLines = 1, softWrap = false, textAlign = TextAlign.Center,
                    autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = style.fontSize),
                )
            } else {
                Text(text, style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace), textAlign = TextAlign.Center)
            }
        }
        Button(onClick = { SetUpComputer.send(context, text) }, Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
            Icon(painterResource(R.drawable.ic_share), contentDescription = null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(SetUpComputer.send, style = MaterialTheme.typography.titleMedium)
        }
        TextButton(onClick = {
            scope.launch {
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(SetUpComputer.subject, text)))
                if (Build.VERSION.SDK_INT < 33) snackbars.showSnackbar(SetUpComputer.copied)
            }
        }) {
            Icon(painterResource(R.drawable.ic_content_copy), contentDescription = null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(if (address) SetUpComputer.copyAddress else SetUpComputer.copyCommand)
        }
    }
}
