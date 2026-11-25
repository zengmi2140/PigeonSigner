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
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// 1. Core warm paper and dark navy ink palette
internal val PaperColor = Color(0xfff6f1e6)         // Warm beige paper background
internal val PaperWhite = Color(0xfffcfaf5)         // Clean warm paper card white
internal val DeepInk = Color(0xff0f1830)            // Official website deep navy ink
internal val TextPrimary = Color(0xff1a2643)        // Primary ink text
internal val TextSecondary = Color(0xff4e5969)      // Secondary muted slate text (>= 4.5:1 on paper)
internal val TextTertiary = Color(0xff737d8c)       // Tertiary caption/helper text
internal val Ink = TextPrimary
internal val Mid = TextSecondary
internal val Faint = TextTertiary
internal val Line = Color(0xffd8d2c5)               // Subtle border and separator line
internal val Hair = Color(0xffe4dbcb)               // Very fine divider line
internal val Soft = Color(0xffece7dc)               // Soft control surface background
internal val Disabled = Color(0xffd7d5ce)           // Disabled button container
internal val DisabledText = Color(0xff686d75)       // Disabled button text

// 2. Semantic foreground, surface, and border tokens
internal val InfoFg = Color(0xff2b5b84)
internal val InfoBg = Color(0xffe9eef3)
internal val InfoBorder = Color(0xffd3dfe9)
internal val SuccessFg = Color(0xff2c705e)
internal val SuccessBg = Color(0xffdcefe7)
internal val SuccessBorder = Color(0xffb7dccd)
internal val WarningFg = Color(0xff78541c)
internal val WarningBg = Color(0xfff7ead0)
internal val WarningBorder = Color(0xffeed5a2)
internal val DangerFg = Color(0xffa63429)
internal val DangerBg = Color(0xfff9e6e0)
internal val DangerBorder = Color(0xffefd0c8)

// 3. Airmail decorative and alias status tones
internal val AirmailRed = Color(0xffd0473f)         // Airmail stripe red (decorative only)
internal val AirmailBlue = Color(0xff3a6fb5)        // Airmail stripe blue (decorative only)
internal val OfflineGreen = SuccessFg               // Offline badge green
internal val OfflineBg = SuccessBg                  // Offline badge background
internal val SignetOchre = WarningFg                // Signet network ochre yellow
internal val SignetBg = WarningBg                   // Signet banner background
internal val SignetBannerBorder = WarningBorder     // Signet banner bottom border

// 4. Six-tier typography scale (Display / H1 / H2 / Body / Secondary / Caption)
internal object AppText {
    val Display = TextStyle(
        fontSize = 30.sp,
        lineHeight = 38.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = FontFamily.SansSerif,
        fontFeatureSettings = "tnum",
    )
    val H1 = TextStyle(
        fontSize = 24.sp,
        lineHeight = 32.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = FontFamily.SansSerif,
    )
    val H2 = TextStyle(
        fontSize = 17.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = FontFamily.SansSerif,
    )
    val Body = TextStyle(
        fontSize = 15.sp,
        lineHeight = 23.sp,
        fontWeight = FontWeight.Normal,
        fontFamily = FontFamily.SansSerif,
    )
    val BodyStrong = TextStyle(
        fontSize = 15.sp,
        lineHeight = 23.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = FontFamily.SansSerif,
    )
    val Secondary = TextStyle(
        fontSize = 13.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
        fontFamily = FontFamily.SansSerif,
    )
    val Caption = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium,
        fontFamily = FontFamily.SansSerif,
    )
}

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
