package com.snowyghost.ovenlight

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.time.Instant
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * What the chrome says while a page shows its app's Keep Warm copy: when the copy was made,
 * or that Ovenlight is looking for the computer, that the copy can go live, or that a change
 * wasn't saved. It says too when a live page's own calls can't reach its computer
 * ([cantReach]). The pill says it in full, and the handle in short, so it shows as one whether
 * the pill is out or tucked away, and nothing covers the app's own controls.
 */
data class CopyLabel(
    val text: String, val tag: String, val icon: Int = copyIcon, val clickLabel: String? = ConnectionCopy.aboutCopy,
    /** The handle says it in full, as a copy first shows ([AppPage.spellsOutCopy]). */
    val spelledOut: Boolean = false,
) {
    /** What the handle says: the tag, or the label in full while [spelledOut]. */
    val handleTag: String get() = if (spelledOut) text else tag

    companion object {
        /** How long the handle spells a copy's label out as the copy first shows. */
        const val SPELLED_OUT_MILLIS = 4_000L

        /**
         * [downApp] names the app when the computer answers and the app on it is what doesn't.
         * [goLive] names it while the copy stays for the person's own text though its computer
         * answers ([AppPage.offersLive]), and Not saved over it still offers it when tapped.
         * [spelledOut] holds only for the copy's own label: the others already say more.
         */
        fun of(
            made: Instant, owner: String?, looking: Boolean, notSaved: Boolean, downApp: String? = null, now: Instant = Instant.now(),
            hours24: Boolean, spelledOut: Boolean = false, goLive: String? = null,
        ) = when {
            looking -> CopyLabel(downApp?.let(ConnectionCopy::tryingAgain) ?: ConnectionCopy.lookingFor(owner), ConnectionCopy.lookingTag)
            // A moment's answer to the person's own change, over the offer.
            notSaved -> CopyLabel(ConnectionCopy.notSaved, ConnectionCopy.notSavedTag, clickLabel = if (goLive != null) ConnectionCopy.aboutGoLive else ConnectionCopy.aboutCopy)
            goLive != null -> CopyLabel(ConnectionCopy.canGoLive(goLive), ConnectionCopy.goLive, goLiveIcon, ConnectionCopy.aboutGoLive)
            else -> CopyLabel(ConnectionCopy.copyFrom(made, now, hours24), ConnectionCopy.copyTag(made, now, hours24), spelledOut = spelledOut)
        }

        /** A live page's calls that can't reach its computer, or Try again looking for it. */
        fun cantReach(owner: String?, looking: Boolean) =
            if (looking) CopyLabel(ConnectionCopy.lookingFor(owner), ConnectionCopy.lookingTag, R.drawable.ic_computer, ConnectionCopy.aboutCantReach)
            else CopyLabel(ConnectionCopy.cantReachComputer(owner), ConnectionCopy.cantReachTag, R.drawable.ic_computer, ConnectionCopy.aboutCantReach)

        /** For a few seconds after a page comes back live from its copy. Nothing to tap: there's nothing to say past it. */
        val liveAgain = CopyLabel(ConnectionCopy.liveAgainTag, ConnectionCopy.liveAgainTag, R.drawable.ic_check_circle, clickLabel = null)

        /** The chrome's label: the copy's, else calls that can't reach the computer, else Live again while [liveAgain] ([liveAgainShown]). */
        fun shown(copy: CopyLabel?, cantReach: CopyLabel?, liveAgain: Boolean) = copy ?: cantReach ?: this.liveAgain.takeIf { liveAgain }

        /** Material Symbols' `history`, iPhone's `clock.arrow.circlepath`. */
        val copyIcon = R.drawable.ic_history

        /** Material Symbols' `refresh`, iPhone's `arrow.clockwise.circle`: going live loads the page fresh. */
        val goLiveIcon = R.drawable.ic_refresh
    }
}

/** The pill's part for a copy, or for calls that can't reach the computer. Tapping it says what's up and offers Try again. */
@Composable
fun CopyLabelButton(label: CopyLabel, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier
            .clip(CircleShape)
            .then(label.clickLabel?.let { Modifier.clickable(role = Role.Button, onClickLabel = it, onClick = onClick) } ?: Modifier)
            .semantics { contentDescription = label.text }
            .heightIn(min = 48.dp)
            .padding(start = 8.dp, end = if (label.clickLabel != null) 8.dp else 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(label.icon), contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            // In full when the pill has room, else as the handle says it. The button's description keeps the full text.
            val style = MaterialTheme.typography.labelLarge
            Layout(
                content = {
                    Text(label.text, style = style, color = colors.onSurface, maxLines = 1, softWrap = false, modifier = Modifier.clearAndSetSemantics { testTag = LABEL_FULL })
                    Text(
                        label.tag, style = style, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clearAndSetSemantics { testTag = LABEL_TAG },
                    )
                },
                // Weighted, so the Row measures the chevron first and the words take what's left.
                modifier = Modifier.weight(1f, fill = false),
            ) { (full, tag), constraints ->
                val shown = if (full.maxIntrinsicWidth(constraints.maxHeight) <= constraints.maxWidth) full else tag
                val placed = shown.measure(constraints.copy(minWidth = 0))
                layout(placed.width, placed.height) { placed.place(0, 0) }
            }
            // A button's label shows it opens more: the pill's own chevron, turned to point on.
            if (label.clickLabel != null) {
                Icon(painterResource(R.drawable.ic_expand_more), contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp).rotate(-90f))
            }
        }
    }
}

/** Test tags for the label's two spellings, so a test can see which one the pill shows. */
internal const val LABEL_FULL = "label in full"
internal const val LABEL_TAG = "label as its tag"

/**
 * What TalkBack hears as the page goes to its copy and back, of a change the copy turned down,
 * and as a live page's calls stop reaching its computer and come back: each [say] is announced
 * once, from a live region that's empty in between.
 */
@Stable
class CopyAnnouncer {
    var text by mutableStateOf("")
        private set

    suspend fun say(words: String) {
        text = ""
        withFrameNanos {}
        text = words
        delay(5_000)
        if (text == words) text = ""
    }
}

/** Says each return to live after [backLive]'s first value, unless Ovenlight's lock is up ([locked]) and hides the app. */
suspend fun CopyAnnouncer.sayLiveAgain(backLive: StateFlow<Int>, locked: StateFlow<Boolean>, app: String) = coroutineScope {
    backLive.drop(1).collect { if (!locked.value) launch { say(ConnectionCopy.liveAgain(app)) } }
}

/** Says the copy can go live each time its label starts to offer it ([offersLive]), unless Ovenlight's lock is up ([locked]). */
suspend fun CopyAnnouncer.sayCanGoLive(offersLive: StateFlow<Boolean>, locked: StateFlow<Boolean>, app: String): Nothing = coroutineScope {
    offersLive.collect { if (it && !locked.value) launch { say(ConnectionCopy.canGoLiveSaid(app)) } }
}

/** For 3 seconds after each return to live past [backLive]'s first value, so the reader sees Live again where the copy's label was. */
@Composable
fun liveAgainShown(backLive: StateFlow<Int>): Boolean {
    var shown by remember(backLive) { mutableStateOf(false) }
    LaunchedEffect(backLive) {
        backLive.drop(1).collectLatest {
            shown = true
            delay(3_000)
            shown = false
        }
    }
    return shown
}

@Composable
fun CopyAnnouncements(announcer: CopyAnnouncer) {
    // A point's size: an empty node, or one without a size, says nothing.
    Box(Modifier.size(1.dp).semantics { liveRegion = LiveRegionMode.Polite; if (announcer.text.isNotEmpty()) contentDescription = announcer.text })
}

/**
 * The handle's tag for a copy, or for calls that can't reach the computer, in the band the handle already takes, on the pill's own surface
 * so it reads on any band. It keeps to the band at any font size, out of the way of the app's
 * own controls: its text stops growing at the phone's default size.
 */
@Composable
fun CopyTag(tag: String, modifier: Modifier = Modifier, icon: Int = CopyLabel.copyIcon) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val capped = remember(density) { Density(density.density, minOf(density.fontScale, 1f)) }
    CompositionLocalProvider(LocalDensity provides capped) {
        Row(
            modifier
                .height(18.dp)
                .background(colors.surfaceContainer, CircleShape)
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(icon), contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(12.dp))
            Text(tag, style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold), color = colors.onSurface, maxLines = 1)
        }
    }
}
