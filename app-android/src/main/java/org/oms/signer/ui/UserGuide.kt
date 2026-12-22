package org.oms.signer.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.oms.signer.R

internal enum class GuideStep(@param:StringRes val label: Int, @param:StringRes val title: Int) {
    PREPARE(R.string.help_usage_prepare, R.string.help_usage_step1_title),
    ADD(R.string.help_usage_add, R.string.help_usage_step2_title),
    CONNECT(R.string.help_usage_connect, R.string.help_usage_step3_title),
    VERIFY(R.string.help_usage_verify, R.string.help_usage_step4_title),
    SIGN(R.string.help_usage_sign, R.string.help_usage_step5_title),
    RETURN(R.string.help_usage_return, R.string.help_usage_step6_title),
}

@Composable internal fun UserGuide(
    step: GuideStep,
    onStep: (GuideStep) -> Unit,
    onBackup: () -> Unit,
    onSafety: () -> Unit,
    onDone: () -> Unit,
) {
    val scroll = LocalPageScroll.current
    LaunchedEffect(step) { scroll.scrollTo(0) }
    val compact = LocalViewport.current < 690.dp
    val last = step == GuideStep.RETURN
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        DeviceDiagram()
        Spacer(Modifier.height(if (compact) 12.dp else 20.dp))
        // Leave space for the diagram, help links and page padding. Long pages scroll as a unit.
        SubtleCard(
            modifier = Modifier.heightIn(min = (LocalViewport.current - 194.dp).coerceAtLeast(0.dp)),
            spacing = 0.dp,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = if (compact) 12.dp else 16.dp),
        ) {
            StepSelector(step, onStep)
            Hairline()
            Text(
                stringResource(step.title),
                Modifier.padding(top = 16.dp, bottom = 12.dp).semantics { heading() },
                style = AppText.H2,
                color = DeepInk,
            )
            GuideContent(step, compact)
            Spacer(Modifier.weight(1f))
            Row(
                Modifier.fillMaxWidth().padding(top = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (step != GuideStep.PREPARE) {
                    GuideButton(Modifier.weight(1f), R.string.help_usage_previous, previous = true) {
                        onStep(GuideStep.entries[step.ordinal - 1])
                    }
                }
                GuideButton(
                    Modifier.weight(1.5f),
                    if (last) R.string.help_usage_finish else R.string.help_usage_next,
                    last = last,
                ) {
                    if (last) onDone() else onStep(GuideStep.entries[step.ordinal + 1])
                }
            }
        }
        Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!last) {
                GuideLink(Modifier.weight(1f, fill = false), R.string.help_usage_backup, onBackup) {
                    Image(painterResource(R.drawable.guide_backup), contentDescription = null)
                }
                Box(Modifier.width(1.dp).height(14.dp).background(Line))
            }
            GuideLink(Modifier.weight(1f, fill = false), R.string.settings_page_safety, onSafety) {
                Icon(IconKind.SHIELD_CHECK, TextSecondary, 16.dp)
            }
        }
    }
}

@Composable private fun DeviceDiagram() {
    // Only the illustrations share their row with the connectors. Each label gets a full third.
    val linkWidth = 52.dp
    Row(Modifier.fillMaxWidth().padding(horizontal = linkWidth / 2), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.guide_wallet), contentDescription = null)
        }
        DiagramLink(Modifier.width(linkWidth), stringResource(R.string.help_usage_qr))
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Icon(IconKind.PIGEON, size = 40.dp)
        }
        DiagramLink(Modifier.width(linkWidth), "NFC")
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Image(painterResource(R.drawable.guide_card), contentDescription = null)
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        for (name in listOf(R.string.help_usage_wallet, R.string.help_usage_phone, R.string.help_usage_card)) {
            Text(
                stringResource(name), Modifier.weight(1f),
                style = AppText.Secondary.copy(fontWeight = AppText.Quiet.fontWeight),
                color = DeepInk, textAlign = TextAlign.Center,
            )
        }
    }
    Row(Modifier.fillMaxWidth()) {
        for (role in listOf(R.string.help_usage_wallet_role, R.string.help_usage_phone_role, R.string.help_usage_card_role)) {
            Text(stringResource(role), Modifier.weight(1f), style = AppText.Caption, color = TextSecondary, textAlign = TextAlign.Center)
        }
    }
}

@Composable private fun DiagramLink(modifier: Modifier, label: String) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = AppText.Caption, color = TextTertiary, textAlign = TextAlign.Center)
        Image(painterResource(R.drawable.guide_link), contentDescription = null)
    }
}

@Composable private fun StepSelector(current: GuideStep, onStep: (GuideStep) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth().selectableGroup()) {
        val count = if (maxWidth < 216.dp * LocalDensity.current.fontScale) 3 else 6
        val inset = maxWidth / (2 * count)
        Column {
            GuideStep.entries.chunked(count).forEach { steps ->
                Box {
                    Box(
                        Modifier.padding(top = 14.dp, start = inset, end = inset)
                            .fillMaxWidth().height(1.dp).background(Soft),
                    )
                    Row(Modifier.fillMaxWidth()) {
                        steps.forEach { step ->
                            val selected = current == step
                            Column(
                                Modifier.weight(1f).clip(AppShape.Small).testTag("guide_step_${step.ordinal + 1}")
                                    .selectable(selected, role = Role.Tab) { onStep(step) }.padding(bottom = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Box(
                                    Modifier.background(SurfaceWhite).padding(horizontal = 3.dp)
                                        .sizeIn(minWidth = 28.dp, minHeight = 28.dp)
                                        .background(if (selected) BrandBlue else NeutralBg, CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text((step.ordinal + 1).toString(), style = AppText.Quiet, color = if (selected) SurfaceWhite else TextSecondary)
                                }
                                Text(stringResource(step.label), style = AppText.Caption, color = if (selected) BrandBlue else TextSecondary)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun GuideButton(
    modifier: Modifier,
    label: Int,
    previous: Boolean = false,
    last: Boolean = false,
    onClick: () -> Unit,
) {
    val color = if (previous) DeepInk else SurfaceWhite
    Row(
        modifier.clip(AppShape.Pill)
            .then(if (previous) Modifier.border(1.dp, Line, AppShape.Pill) else Modifier.background(DeepInk))
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (previous) Icon(IconKind.BACK, color, 16.dp)
        Text(stringResource(label), Modifier.weight(1f, fill = false), style = AppText.Quiet, color = color, textAlign = TextAlign.Center)
        if (!previous && !last) Icon(IconKind.CHEVRON, color, 16.dp)
    }
}

@Composable private fun GuideLink(modifier: Modifier, label: Int, onClick: () -> Unit, icon: @Composable () -> Unit) {
    Row(
        modifier.clip(AppShape.Small).clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        icon()
        Text(stringResource(label), style = AppText.Caption, color = TextSecondary, textAlign = TextAlign.Center)
    }
}

@Composable private fun GuideContent(step: GuideStep, compact: Boolean) {
    val body = if (compact) AppText.Secondary else AppText.Body
    @Composable fun paragraph(id: Int, title: Int? = null) {
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
            if (title != null) Text(stringResource(title), style = AppText.Quiet, color = DeepInk)
            Text(stringResource(id), style = body, color = TextSecondary)
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 9.dp else 12.dp)) {
        when (step) {
            GuideStep.PREPARE -> {
                paragraph(R.string.help_usage_step1_phone, R.string.help_usage_phone)
                paragraph(R.string.help_usage_step1_card, R.string.help_usage_card)
            }
            GuideStep.ADD -> {
                paragraph(R.string.help_usage_step2_intro)
                paragraph(R.string.help_usage_step2_create, R.string.help_usage_step2_new)
                paragraph(R.string.help_usage_step2_read, R.string.help_usage_step2_existing)
                paragraph(R.string.help_usage_step2_save)
            }
            GuideStep.CONNECT -> {
                paragraph(R.string.help_usage_step3_intro)
                paragraph(R.string.help_usage_step3_export, R.string.help_usage_step3_single)
                paragraph(R.string.help_usage_step3_import, R.string.help_usage_step3_multi)
            }
            GuideStep.VERIFY -> {
                paragraph(R.string.help_usage_step4_show, R.string.help_usage_wallet)
                paragraph(R.string.help_usage_step4_scan, R.string.help_usage_phone)
                paragraph(R.string.help_usage_step4_share)
                Text(stringResource(R.string.help_usage_step4_warning), style = AppText.Quiet, color = DeepInk)
            }
            GuideStep.SIGN -> {
                paragraph(R.string.help_usage_step5_create)
                paragraph(R.string.help_usage_step5_review)
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    listOf(
                        R.string.help_usage_step5_payments, R.string.help_usage_step5_change,
                        R.string.help_usage_step5_fee, R.string.help_usage_step5_warnings,
                    ).forEach {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.padding(top = 9.dp).size(4.dp).background(BrandBlue, CircleShape))
                            Text(stringResource(it), style = body, color = TextSecondary)
                        }
                    }
                }
                paragraph(R.string.help_usage_step5_sign)
            }
            GuideStep.RETURN -> {
                paragraph(R.string.help_usage_step6_scan)
                paragraph(R.string.help_usage_step6_broadcast)
                Hairline()
                GuideBackup()
            }
        }
    }
}

@Composable internal fun GuideBackup() {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(IconKind.SHIELD_CHECK, DeepInk, 17.dp)
            Text(stringResource(R.string.help_usage_backup_title), style = AppText.Quiet, color = DeepInk)
        }
        Text(stringResource(R.string.help_usage_backup_body), style = AppText.Secondary, color = TextSecondary)
    }
}
