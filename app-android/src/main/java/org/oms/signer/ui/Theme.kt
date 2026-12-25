package org.oms.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal val AppBg = Color(0xfff2f4f8)
internal val SurfaceWhite = Color.White
internal val DeepInk = Color(0xff0f172a)
internal val TextPrimary = DeepInk
internal val TextSecondary = Color(0xff475569)
internal val TextTertiary = Color(0xff64748b)
internal val Line = Color(0xffcbd5e1)
internal val Hair = DeepInk.copy(alpha = 0.075f)
internal val Soft = Color(0xffe2e8f0)
internal val Disabled = Soft
internal val DisabledText = TextSecondary
internal val DisabledOnLight = Color(0xff8290a3)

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
internal val IconWell = Color(0xffeaeff6)
internal val Chevron = Color(0xff94a3b8)
internal val WarningSurface = Color(0xfffffdf7)
internal val WarningTint = Color(0xfffef3c7)
internal val WarningDash = Color(0xffd97706)
internal val BadgeNeutral = Color(0xffe6ebf2)
internal val TextEmphasis = Color(0xff334155)
internal val DisabledOutline = Color(0xffd9d9d9)
internal val ScannerCorner = Color(0xff3b82f6)
internal val SheetScrim = DeepInk.copy(alpha = 0.48f)
internal val ViewfinderScrim = DeepInk.copy(alpha = 0.72f)

internal val OfflineGreen = Color(0xff059669)
internal val OfflineBg = SuccessBg
internal val SuccessOutline = Color(0xffa7f3d0)
internal val InfoOutline = Color(0xffbfdbfe)
internal val WarningAccent = Color(0xffb45309)
internal val WarningOutline = Color(0xfffde68a)
internal val DangerAccent = Color(0xffdc2626)
internal val DangerOutline = Color(0xfffecaca)
internal val SignetOchre = WarningAccent
internal val SignetBg = WarningBg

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
        fontSize = 30.sp, lineHeight = 36.sp,
        fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace,
        fontFeatureSettings = "tnum",
    )
    val Value = Display.copy(fontSize = 26.sp, lineHeight = 32.sp)
    val H1 = TextStyle(fontSize = 21.sp, lineHeight = 28.sp, fontWeight = FontWeight.Bold)
    val H2 = TextStyle(fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold)
    val BodyStrong = H2
    val RowTitle = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold)
    val Body = TextStyle(fontSize = 15.sp, lineHeight = 22.sp)
    val Quiet = Body.copy(fontWeight = FontWeight.SemiBold)
    val Secondary = TextStyle(fontSize = 14.sp, lineHeight = 20.sp)
    val Small = TextStyle(fontSize = 13.sp, lineHeight = 18.sp)
    val Caption = TextStyle(fontSize = 12.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
}

internal val LocalPageScroll = staticCompositionLocalOf<ScrollState> { error("page scroll missing") }
/** Height available to the current page, used to keep QR codes fully on screen. */
internal val LocalViewport = compositionLocalOf { 600.dp }
/** Preference for reduced motion (respects system accessibility settings / battery). */
internal val LocalReducedMotion = staticCompositionLocalOf { false }

/**
 * Clean white card frame for QR codes.
 * INVARIANT: Borders must NEVER intrude into the 4-module quiet zone of QR codes.
 * `QrImage` already embeds the 4-module quiet zone (`MARGIN = 4`), so full-width export
 * screens may pass `PaddingValues(0.dp)`; dialogs keep the default `14.dp` padding.
 */
@Composable internal fun QrFrame(
    modifier: Modifier = Modifier,
    innerPadding: PaddingValues = PaddingValues(14.dp),
    content: @Composable () -> Unit,
) {
    Box(
        modifier = modifier
            .clip(AppShape.Inset)
            .background(SurfaceWhite)
            .border(1.dp, Hair, AppShape.Inset)
            .padding(innerPadding),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}
