package com.snowyghost.ovenlight

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** The light's level while the lock screen waits. */
private const val RESTING_LAMP_LEVEL = 0.35f

/**
 * The name's look at one level of the light: its fill from the top of the letters (down to 32%
 * of its line) to the bottom (from 79%, the baseline), and the shadow straight below them, its
 * blur a Gaussian's sigma and its drop in dp. A [flat] look is one ink, set with a color.
 */
data class WordmarkLook(
    val top: Color, val bottom: Color, val shadow: Color, val shadowOpacity: Float, val blur: Float, val drop: Float, val flat: Boolean = false,
) {
    companion object {
        // The contrast ink in Light. Dark's is white, since onSurface lit in Dark is dimmer than the shaded lit fill.
        private val LIGHT_INK = ovenColorScheme(dark = false, highContrast = true).onSurface

        // At rest, then lit. Light at rest has no shadow: it is the lit one at 0%, so it fades in.
        val DARK = WordmarkLook(Color(0xFFF0E2CF), Color(0xFFC6AC90), Color(0xFF000000), shadowOpacity = 0.35f, blur = 5f, drop = 2f) to
            WordmarkLook(Color(0xFFFFFCF6), Color(0xFFF6DDBA), Color(0xFF341A06), shadowOpacity = 0.7f, blur = 7f, drop = 3f)
        val LIGHT = WordmarkLook(Color(0xFF4C3020), Color(0xFF2A170C), Color(0xFF963C0A), shadowOpacity = 0f, blur = 5f, drop = 2f) to
            WordmarkLook(Color(0xFF93410F), Color(0xFF3A1C0B), Color(0xFF963C0A), shadowOpacity = 0.2f, blur = 5f, drop = 2f)

        /**
         * At the lamp's [level]: the rest look at the resting level and below, the lit look at 1
         * and above, and each value on a straight line between, colors by sRGB channel, as on iPhone.
         * With [contrast] the name is flat and only Dark's black shadow moves, to full when lit.
         */
        fun at(level: Float, dark: Boolean, contrast: Boolean = false): WordmarkLook {
            val (rest, lit) = if (dark) DARK else LIGHT
            val t = ((level - RESTING_LAMP_LEVEL) / (1 - RESTING_LAMP_LEVEL)).coerceIn(0f, 1f)
            if (contrast) {
                val ink = if (dark) Color.White else LIGHT_INK
                return WordmarkLook(ink, ink, Color.Black, shadowOpacity = if (dark) 0.35f + 0.65f * t else 0f, blur = 5f, drop = 2f, flat = true)
            }
            fun mix(a: Float, b: Float) = a * (1 - t) + b * t
            fun mixColor(a: Color, b: Color) = Color(mix(a.red, b.red), mix(a.green, b.green), mix(a.blue, b.blue))
            return WordmarkLook(
                mixColor(rest.top, lit.top), mixColor(rest.bottom, lit.bottom), mixColor(rest.shadow, lit.shadow),
                mix(rest.shadowOpacity, lit.shadowOpacity), mix(rest.blur, lit.blur), mix(rest.drop, lit.drop),
            )
        }
    }
}

/**
 * The name's size: at most 1.5 times its own in dp, which leaves about 25 dp clear at each side of
 * a 360 dp phone. The cap is in dp because Compose scales large text by less than the font scale,
 * on every Android version.
 */
fun wordmarkSize(density: Density): TextUnit =
    with(density) { minOf(OvenType.wordmark.fontSize.toDp(), (OvenType.wordmark.fontSize.value * 1.5f).dp).toSp() }

/** Whether the name takes its flat look: the contrast setting, or High contrast text where Android can read it. */
@Composable
fun rememberWordmarkContrast(): Boolean {
    val highContrastText = rememberHighContrastText()
    return LocalHighContrast.current || highContrastText
}

/**
 * Shown whenever Ovenlight is locked, and as it fades away after an unlock. The system's
 * unlock prompt opens on its own when Ovenlight comes to the front locked; the button is for
 * trying again.
 *
 * Locked, the light is low; the prompt switches it on, the way you turn on an oven light to
 * look inside. It drops back when the prompt goes, and stays on once Ovenlight unlocks, while
 * the lock screen fades.
 */
@Composable
fun LockScreen(isLocked: Boolean, isAuthenticating: Boolean, lastError: String?, onUnlock: () -> Unit) {
    var appeared by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { appeared = true }
    val level = if (appeared && (isAuthenticating || !isLocked)) 1f else RESTING_LAMP_LEVEL
    val nameLevel by animateFloatAsState(level, LampSpring, label = "wordmark")
    val contrast = rememberWordmarkContrast()
    val view = LocalView.current
    val density = LocalDensity.current
    // A failed unlock shakes the message, with the iOS keyframes, and a reject haptic.
    val shake = remember { Animatable(0f) }
    LaunchedEffect(lastError) {
        if (lastError == null) return@LaunchedEffect
        if (Build.VERSION.SDK_INT >= 30) view.performHapticFeedback(HapticFeedbackConstants.REJECT)
        shake.animateTo(0f, keyframes {
            durationMillis = 380
            -9f at 70
            8f at 160
            -5f at 240
            3f at 310
        })
    }
    val lockedDescription = stringResource(R.string.lock_locked_description)
    val largeText = density.fontScale >= 1.5f
    // As a pane, TalkBack announces the lock as it appears, which its message's live region can't.
    Box(Modifier.fillMaxSize().background(LocalOvenColors.current.ovenInterior).semantics { paneTitle = lockedDescription }) {
        LampLight(level)
        // The wordmark on its rack near the top, clear of the unlock prompt's sheet at the bottom,
        // measured from below the status bar (or a cutout reaching lower), as iOS measures from its safe area.
        val statusBar = WindowInsets.statusBars.union(WindowInsets.displayCutout).asPaddingValues().calculateTopPadding()
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val top = statusBar + maxHeight * (if (largeText) 0.06f else 0.16f)
            Column(Modifier.fillMaxSize().navigationBarsPadding()) {
                // Scrolls only when the largest text sizes don't fit above the button.
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(top = top),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val look = WordmarkLook.at(nameLevel, isSystemInDarkTheme(), contrast)
                    val name = OvenType.wordmark.copy(fontSize = wordmarkSize(density))
                    val shadowColor = look.shadow.copy(alpha = look.shadowOpacity)
                    // Android blurs a radius r with a sigma of 0.57735 r + 0.5 px.
                    val shadow = Shadow(shadowColor, Offset(0f, look.drop * density.density), (look.blur * density.density - 0.5f) / 0.57735f)
                    // The message speaks for the whole block.
                    Box(Modifier.clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
                        // Android draws a shadow in the brush's colors, so the shaded name's shadow comes from a
                        // copy beneath it, whose ink at 1/255 shows nothing. Android documents an opaque shadow
                        // as taking the ink's alpha, so the copy's shadow stops short of opaque.
                        if (!look.flat) {
                            val under = shadow.copy(color = shadowColor.copy(alpha = minOf(look.shadowOpacity, 254 / 255f)))
                            Text("Ovenlight", color = shadowColor.copy(alpha = 1 / 255f), style = name.copy(shadow = under))
                        }
                        Text(
                            "Ovenlight",
                            // High contrast text takes its ink from this color and ignores a brush.
                            color = if (look.flat) look.top else Color.Unspecified,
                            style = name.copy(
                                // Over the text's own box, the font's line from ascender to descender.
                                brush = if (look.flat) null else Brush.verticalGradient(0.32f to look.top, 0.79f to look.bottom),
                                shadow = if (look.flat) shadow else null,
                            ),
                        )
                    }
                    AnimatedContent(lastError, transitionSpec = { fadeIn() togetherWith fadeOut() }, label = "lock message") { error ->
                        Box(
                            Modifier
                                .padding(horizontal = 24.dp)
                                .offset { IntOffset(with(density) { shake.value.dp.toPx() }.roundToInt(), 0) }
                                .clearAndSetSemantics {
                                    contentDescription = error ?: lockedDescription
                                    liveRegion = LiveRegionMode.Polite
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (error == null) {
                                Text(stringResource(R.string.lock_locked), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            } else {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(painterResource(R.drawable.ic_error), contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                                    Text(error, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
                                }
                            }
                        }
                    }
                }
                // The button rests above the navigation bar.
                Box(Modifier.fillMaxWidth().padding(vertical = 16.dp), contentAlignment = Alignment.Center) {
                    FilledTonalButton(
                        onClick = onUnlock,
                        modifier = Modifier.padding(horizontal = 24.dp).widthIn(max = 440.dp).fillMaxWidth().heightIn(min = 56.dp),
                        contentPadding = ButtonDefaults.ButtonWithIconContentPadding,
                    ) {
                        Icon(painterResource(R.drawable.ic_lock_open_right), contentDescription = null, tint = LocalOvenColors.current.ember)
                        Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                        Text(stringResource(R.string.lock_unlock), style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}
