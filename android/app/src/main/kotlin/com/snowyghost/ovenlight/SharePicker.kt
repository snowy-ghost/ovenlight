package com.snowyghost.ovenlight

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.UUID
import kotlin.time.TimeSource
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Where a share goes: shown only past the lock, while a hand-off waits. Nothing is preselected or
 * remembered, and only a tap sends. Closing it deletes the item, sent or not (see [AppModel]).
 */
@Composable
internal fun SharePicker(model: AppModel, onClose: () -> Unit) {
    val current by model.router.shareItem.collectAsState()
    // What it showed, as it slides away.
    var last by remember { mutableStateOf(current) }
    current?.let { last = it }
    val item = last ?: return
    // Any app can send a share, so while the picker shows, an overlay can't tap a row: Android 12 and up hide overlays, and below that a row drops a tap through one.
    GuardedFromOverlays()
    val guard = rememberOverlayGuard(item)
    // Nor can a tap meant for the app that sent the share land on a row as the picker shows.
    val counts = rememberGoAhead(item)
    val apps by model.registry.appsFlow.collectAsState()
    val iconRevisions by model.registry.iconRevisions.collectAsState()
    val online by TailnetCore.online.collectAsState()
    val scope = rememberCoroutineScope()
    // Computers that didn't answer. A row looks fine until then, and a tap checks for itself.
    var unreachable by remember { mutableStateOf(emptySet<UUID>()) }
    var sending by remember { mutableStateOf<UUID?>(null) }
    // A new share takes this one's place: what was asked about this one goes with it.
    var confirming by remember(item) { mutableStateOf<WebApp?>(null) }
    var tooLong by remember(item) { mutableStateOf<WebApp?>(null) }
    var failure by remember(item) { mutableStateOf<String?>(null) }

    // Only with its computer answering this moment: the item goes before the app opens, and the
    // share is the page's to load, which a copy never takes (see [AppPage.share]).
    fun send(asked: WebApp) {
        if (asked.shareTarget?.send(item, asked) !is ShareTarget.Send.Request) return
        scope.launch {
            sending = asked.id
            val reach = reach(model, asked)
            sending = null
            // Closed, replaced or locked meanwhile, or the app gone from the list, nothing goes.
            // One still listed goes as it's listed now, its name and its target.
            val app = model.shareMaySend(item, asked) ?: return@launch
            // A failed one keeps the item until its alert's OK closes the picker, so a return
            // to Ovenlight meanwhile finds the same share and leaves the alert up.
            if (reach != Reach.Reached) {
                failure = ShareCopy.cantReach(app, phoneOffline = !TailnetCore.online.value)
                return@launch
            }
            val request = (app.shareTarget?.send(item, app) as? ShareTarget.Send.Request)?.request ?: return@launch
            model.shareHandoff.delete()
            model.pool.share(request, app)
            model.router.open(app)
        }
    }

    fun tapped(app: WebApp) {
        val target = app.shareTarget ?: return
        when {
            target.send(item, app) == ShareTarget.Send.TooLong -> tooLong = app
            app.isShared -> confirming = app
            else -> send(app)
        }
    }

    val rows = ShareRows(apps, item, unreachable)

    @Composable
    fun group(title: String, rows: List<ShareRow>) {
        if (rows.isEmpty()) return
        SettingsGroup(title) {
            for (row in rows) {
                row(row.app.id) { shape ->
                    val icon = rememberIcon(row.app, iconRevisions[row.app.id] ?: 0) { IconDecoder.load(model.registry.iconFile(it)) }
                    Box(guard.modifier) {
                        ShareAppRow(shape, row, icon, isSending = sending == row.app.id, phoneOffline = !online, onClick = if (row.isUnreachable || sending != null) null else guard.tap { if (counts()) tapped(row.app) })
                    }
                }
            }
        }
    }

    GroupedScreen(
        title = stringResource(R.string.share_choose_app), onBack = onClose, scroll = rememberScrollState(),
        navigationIcon = R.drawable.ic_close, navigationLabel = stringResource(R.string.cancel),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
            Surface(shape = MaterialTheme.shapes.large, color = LocalOvenColors.current.groupedRow) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (item.title.isNotEmpty()) Text(item.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (item.text.isNotEmpty()) Text(item.text, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    if (item.url.isNotEmpty()) Text(item.url, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            // Why a row dropped a tap, above them all, since the rows scroll.
            guard.Reason()
            if (rows.isEmpty) Footer(ShareCopy.empty)
            group(ShareCopy.ownGroup, rows.own)
            group(ShareCopy.sharedGroup, rows.shared)
        }
    }

    confirming?.let { app ->
        ShareConfirmation(app, onDismiss = { confirming = null }) {
            confirming = null
            send(app)
        }
    }
    tooLong?.let { app ->
        AlertDialog(
            onDismissRequest = { tooLong = null },
            text = { DialogText(ShareCopy.tooLong(app.name)) },
            confirmButton = { TextButton(onClick = { tooLong = null }) { Text(stringResource(R.string.ok)) } },
        )
    }
    // Nothing's left to send once a send has failed, so the picker goes with its alert.
    failure?.let { words ->
        val done = {
            failure = null
            onClose()
        }
        AlertDialog(
            onDismissRequest = done,
            text = { DialogText(words) },
            confirmButton = { TextButton(onClick = done) { Text(stringResource(R.string.ok)) } },
        )
    }

    // Looks at each app's computer as the picker opens, none waiting on another's sleep, and once
    // it answers reads the app's manifest again, so an app that declared a target since its last
    // read comes in here. A computer that doesn't answer keeps being looked at, so its row wakes
    // with it, for as long as the picker's open.
    LaunchedEffect(Unit) {
        coroutineScope {
            for (app in model.registry.apps.filter { !it.isStarter }) {
                launch {
                    val started = TimeSource.Monotonic.markNow()
                    while (true) {
                        if (reach(model, app) == Reach.Reached) {
                            unreachable = unreachable - app.id
                            model.registry.refreshMetadata(app.id)
                            return@launch
                        }
                        // A node still starting says nothing about the computer, for a while.
                        if (model.nodes.node(app)?.state?.value?.isBusy != true || started.elapsedNow() >= AppLoadGate.reachTimeout) {
                            unreachable = unreachable + app.id
                        }
                        delay(LOOK_AGAIN_MILLIS)
                    }
                }
            }
        }
    }
}

private const val LOOK_AGAIN_MILLIS = 3_000L

/** "Send to Riley’s computer?", before an item goes to someone else's app. */
@Composable
internal fun ShareConfirmation(app: WebApp, onDismiss: () -> Unit, onSend: () -> Unit) {
    val guard = rememberOverlayGuard(app)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(ShareCopy.confirmTitle(app)) },
        text = {
            // Any app can send the share, so while the question asks, an overlay can't tap Send, nor can a tap meant for that app as it shows.
            GuardedFromOverlays()
            DialogText(ShareCopy.confirmMessage(app)) { guard.Reason() }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(ShareCopy.dontSend) } },
        confirmButton = { GoAheadButton(app, ShareCopy.send, guard, onSend) },
    )
}

/** One look at the app's computer, as the load gate's: one listed offline isn't probed, and neither is an app on no tailnet Ovenlight knows. */
private suspend fun reach(model: AppModel, app: WebApp): Reach {
    val node = model.nodes.node(app) ?: return Reach.Unreachable
    return if (node.isListedOffline(app.host)) Reach.Unreachable else node.canReach(app)
}

/** A row out of reach says why: the phone's own network while it has none, as the launcher's tiles do. */
@Composable
internal fun ShareAppRow(shape: Shape, row: ShareRow, icon: Bitmap?, isSending: Boolean, phoneOffline: Boolean, onClick: (() -> Unit)?) {
    SettingsRow(
        shape,
        headline = row.app.name,
        supporting = ShareCopy.whose(row.app),
        color = if (row.isUnreachable) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified,
        leading = { AppIconView(row.app, icon, 36.dp) },
        trailing = when {
            isSending -> ({ LabeledProgress(stringResource(R.string.feedback_sending)) })
            row.isUnreachable -> ({
                Text(if (phoneOffline) ConnectionCopy.offlineStatus else stringResource(R.string.share_cant_be_reached), style = MaterialTheme.typography.bodySmall)
            })
            else -> null
        },
        onClick = onClick,
    )
}
