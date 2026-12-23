package org.oms.signer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import org.oms.signer.R

private val noticeItems = listOf(
    R.string.help_startup_item1_title to R.string.help_startup_item1_body,
    R.string.help_startup_item2_title to R.string.help_startup_item2_body,
    R.string.help_startup_item3_title to R.string.help_startup_item3_body,
    R.string.help_startup_item4_title to R.string.help_startup_item4_body,
)

@Composable internal fun StartupRiskNotice(saving: Boolean, saveFailed: Boolean, onExit: () -> Unit, onAcknowledge: () -> Unit) {
    var details by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    val detailScroll = rememberScrollState()
    var readToEnd by remember { mutableStateOf(false) }
    // Int.MAX_VALUE is the unmeasured ScrollState sentinel, not a readable body.
    LaunchedEffect(scroll) {
        snapshotFlow {
            scroll.viewportSize > 0 && scroll.maxValue != Int.MAX_VALUE && scroll.value >= scroll.maxValue
        }.collect { if (it) readToEnd = true }
    }
    BackHandler { if (details) details = false }
    Box(
        Modifier.fillMaxSize().background(SheetScrim).clickable(
            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
            indication = null, onClick = {}
        ).safeDrawingPadding().padding(horizontal = 16.dp, vertical = 24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            Modifier.fillMaxWidth().clip(AppShape.Large).background(SurfaceWhite).padding(horizontal = 18.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Title(
                stringResource(if (details) R.string.help_startup_details_title else R.string.help_startup_title),
                center = true,
                modifier = Modifier.testTag("startup_notice_title"),
            )
            if (details) {
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(detailScroll),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(stringResource(R.string.help_safety_intro), style = AppText.Secondary, color = TextSecondary)
                    safetyTopics.forEach { topic ->
                        Column(
                            Modifier.fillMaxWidth().clip(AppShape.Control).background(IconWellBg)
                                .padding(horizontal = 12.dp, vertical = 11.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(stringResource(topic.titleRes), style = AppText.Body.copy(fontWeight = FontWeight.Bold), color = DeepInk)
                            topic.paragraphResIds.forEach { paragraphRes ->
                                Text(stringResource(paragraphRes), style = AppText.Secondary, color = TextSecondary)
                            }
                        }
                    }
                }
                Primary(
                    text = stringResource(R.string.help_startup_back),
                    tag = "startup_notice_back",
                    onClick = { details = false },
                )
            } else {
                Box(Modifier.weight(1f, fill = false)) {
                    Column(
                        Modifier.fillMaxWidth().verticalScroll(scroll),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(
                            Modifier.fillMaxWidth().clip(AppShape.Inset).background(IconWellBg)
                                .padding(horizontal = 13.dp, vertical = 2.dp),
                        ) {
                            noticeItems.forEachIndexed { index, (titleRes, bodyRes) ->
                                if (index > 0) Box(Modifier.fillMaxWidth().height(1.dp).background(Hair))
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 11.dp),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.Top,
                                ) {
                                    Box(
                                        Modifier.size(22.dp).clip(AppShape.Pill).background(Soft),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text(
                                            "${index + 1}",
                                            fontFamily = FontFamily.Monospace,
                                            style = AppText.Caption.copy(fontWeight = FontWeight.Bold),
                                            color = TextEmphasis,
                                        )
                                    }
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(stringResource(titleRes), style = AppText.Body.copy(fontWeight = FontWeight.SemiBold), color = DeepInk)
                                        Text(stringResource(bodyRes), style = AppText.Secondary, color = TextSecondary)
                                    }
                                }
                            }
                        }
                        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            TextButton(
                                modifier = Modifier.testTag("startup_notice_details"),
                                onClick = { details = true },
                            ) {
                                Text(
                                    stringResource(R.string.help_startup_details_action),
                                    modifier = Modifier.weight(1f, fill = false),
                                    style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold),
                                    color = TextEmphasis,
                                )
                                Spacer(Modifier.size(4.dp))
                                Icon(IconKind.CHEVRON, TextEmphasis, size = 16.dp)
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                    }
                    if (!readToEnd) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .height(24.dp)
                                .background(Brush.verticalGradient(listOf(Color.Transparent, SurfaceWhite))),
                        )
                    }
                }
                if (saveFailed) Text(stringResource(R.string.help_startup_save_error), color = DangerFg, style = AppText.Secondary)
                if (!readToEnd) Tiny(stringResource(R.string.help_startup_read_gate), center = true)
                Primary(
                    text = stringResource(if (saving) R.string.help_startup_saving else R.string.help_startup_acknowledge),
                    enabled = readToEnd && !saving,
                    tag = "startup_notice_acknowledge",
                    onClick = onAcknowledge,
                )
                Quiet(stringResource(R.string.help_startup_exit), enabled = !saving, tag = "startup_notice_exit", onClick = onExit)
            }
        }
    }
}
