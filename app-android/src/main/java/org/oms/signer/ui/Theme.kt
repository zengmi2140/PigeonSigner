package org.oms.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.dp

// 1. Core warm paper and dark navy ink palette
internal val PaperColor = Color(0xfff6f1e6)         // Warm beige paper background
internal val PaperWhite = Color(0xfffcfaf5)         // Clean warm paper card white
internal val DeepInk = Color(0xff0f1830)            // Official website deep navy ink
internal val Ink = Color(0xff1a2643)                // Main text ink
internal val Mid = Color(0xff5e6878)                // Secondary / muted text
internal val Faint = Color(0xff68717e)              // Light annotation / placeholder
internal val Line = Color(0xffd8d2c5)               // Subtle border and separator line
internal val Hair = Color(0xffe4dbcb)               // Very fine divider line
internal val Soft = Color(0xffece7dc)               // Soft control surface background
internal val Disabled = Color(0xffd7d5ce)           // Disabled button container
internal val DisabledText = Color(0xff686d75)       // Disabled button text

// 2. Airmail and status distinctive tones
internal val AirmailRed = Color(0xffd0473f)         // Airmail stripe red
internal val AirmailBlue = Color(0xff3a6fb5)        // Airmail stripe blue
internal val OfflineGreen = Color(0xff2c705e)       // Offline badge green
internal val OfflineBg = Color(0xffdcefe7)          // Offline badge background
internal val SignetOchre = Color(0xff78541c)        // Signet network ochre yellow
internal val SignetBg = Color(0xfff7ead0)           // Signet banner background
internal val SignetBannerBorder = Color(0xffeed5a2) // Signet banner bottom border

internal val LocalPageScroll = staticCompositionLocalOf<ScrollState> { error("page scroll missing") }
/** Height available to the current page, used to keep QR codes fully on screen. */
internal val LocalViewport = compositionLocalOf { 600.dp }
/** Preference for reduced motion (respects system accessibility settings / battery). */
internal val LocalReducedMotion = staticCompositionLocalOf { false }

/**
 * Striped airmail pattern modifier. Draws repeating 45-degree diagonal stripes of
 * AirmailRed (7dp), PaperWhite (5dp), AirmailBlue (7dp), and PaperWhite (5dp).
 */
internal fun Modifier.airmailStripes(): Modifier = this.drawBehind {
    val redPx = 7.dp.toPx()
    val white1Px = 5.dp.toPx()
    val bluePx = 7.dp.toPx()
    val white2Px = 5.dp.toPx()

    val maxExtent = maxOf(size.width, size.height) * 2.5f

    rotate(-45f, center) {
        var x = -maxExtent
        while (x < maxExtent) {
            drawRect(AirmailRed, Offset(x, -maxExtent), Size(redPx, maxExtent * 2))
            x += redPx
            drawRect(PaperWhite, Offset(x, -maxExtent), Size(white1Px, maxExtent * 2))
            x += white1Px
            drawRect(AirmailBlue, Offset(x, -maxExtent), Size(bluePx, maxExtent * 2))
            x += bluePx
            drawRect(PaperWhite, Offset(x, -maxExtent), Size(white2Px, maxExtent * 2))
            x += white2Px
        }
    }
}

/**
 * Standard airmail frame for QR codes and envelopes.
 * INVARIANT: Inner padding is enforced at >= 12.dp with pure white background so stripes
 * NEVER intrude into the 4-module quiet zone of QR codes.
 */
@Composable internal fun AirmailFrame(
    modifier: Modifier = Modifier,
    innerPadding: PaddingValues = PaddingValues(12.dp),
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .airmailStripes()
            .padding(6.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(Color.White)
            .padding(innerPadding),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

internal fun Modifier.paperSurface(): Modifier = background(PaperColor).drawWithCache {
    val dots = Path()
    val step = 5.dp.toPx()
    var y = 0f
    while (y < size.height) {
        var x = 0f
        while (x < size.width) {
            val r = 0.45.dp.toPx()
            dots.addOval(Rect(x - r, y - r, x + r, y + r))
            x += step
        }
        y += step
    }
    onDrawBehind { drawPath(dots, Color(0xffab9271).copy(alpha = 0.10f)) }
}
