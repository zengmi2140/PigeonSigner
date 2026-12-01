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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val PaperColor = Color(0xfff2f4f8)
internal val PaperWhite = Color.White
internal val DeepInk = Color(0xff0f172a)
internal val TextPrimary = DeepInk
internal val TextSecondary = Color(0xff475569)
internal val TextTertiary = Color(0xff64748b)
internal val Ink = TextPrimary
internal val Mid = TextSecondary
internal val Faint = TextTertiary
internal val Line = Color(0xffcbd5e1)
internal val Hair = DeepInk.copy(alpha = 0.075f)
internal val Soft = Color(0xffe2e8f0)
internal val Disabled = Soft
internal val DisabledText = TextSecondary

internal val BrandBlue = Color(0xff1d4ed8)
internal val InfoFg = Color(0xff1e40af)
internal val InfoBg = Color(0xffeff6ff)
internal val InfoBorder = BrandBlue.copy(alpha = 0.16f)
internal val SuccessFg = Color(0xff065f46)
internal val SuccessBg = Color(0xffecfdf5)
internal val SuccessBorder = Color(0xff059669).copy(alpha = 0.18f)
internal val WarningFg = Color(0xff92400e)
internal val WarningBg = Color(0xfffffbeb)
internal val WarningBorder = Color(0xffb45309).copy(alpha = 0.20f)
internal val DangerFg = Color(0xff991b1b)
internal val DangerBg = Color(0xfffef2f2)
internal val DangerBorder = Color(0xffdc2626).copy(alpha = 0.18f)
internal val NeutralFg = Color(0xff475569)
internal val NeutralBg = Color(0xfff1f5f9)
internal val NeutralBorder = Color(0xffe2e8f0)
internal val IconWellBg = Color(0xfff5f7fa)

internal val AirmailRed = Color(0xffd0473f)
internal val AirmailBlue = BrandBlue
internal val OfflineGreen = SuccessFg
internal val OfflineBg = SuccessBg
internal val SignetOchre = WarningFg
internal val SignetBg = WarningBg
internal val SignetBannerBorder = WarningBorder

internal object AppShape {
    val Large = RoundedCornerShape(24.dp)
    val Inset = RoundedCornerShape(16.dp)
    val Control = RoundedCornerShape(12.dp)
    val Small = RoundedCornerShape(8.dp)
    val Pill = RoundedCornerShape(999.dp)
    val Sheet = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)
}

internal object AppText {
    val Display = TextStyle(
        fontSize = 28.sp, lineHeight = 34.sp,
        fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace,
        fontFeatureSettings = "tnum",
    )
    val Value = Display.copy(fontSize = 24.sp, lineHeight = 30.sp)
    val H1 = TextStyle(fontSize = 18.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold)
    val H2 = TextStyle(fontSize = 15.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
    val BodyStrong = H2
    val Body = TextStyle(fontSize = 13.sp, lineHeight = 20.sp)
    val Quiet = Body.copy(fontWeight = FontWeight.Medium)
    val Secondary = TextStyle(fontSize = 12.sp, lineHeight = 18.sp)
    val Caption = TextStyle(fontSize = 11.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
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
            .clip(AppShape.Inset)
            .airmailStripes()
            .padding(6.dp)
            .clip(AppShape.Small)
            .background(Color.White)
            .padding(innerPadding),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

// Compatibility entry point for pages that still use the old surface modifier.
internal fun Modifier.paperSurface(): Modifier = background(PaperColor)
