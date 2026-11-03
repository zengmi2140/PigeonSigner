package org.oms.signer.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import org.oms.signer.card.NfcAvailability
import org.oms.signer.card.NfcReaderState
import org.oms.signer.card.NfcReaderStatus
import org.oms.signer.session.cardResetOutcomeMessage
import org.oms.signer.session.CardResetStage
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.bindings.CardResetOutcome

@Composable internal fun CardResetScreen(state: HostState, session: SessionController, nfc: NfcReaderState, words: List<String>) {
    val flow = session.cardReset
    val view = state.cardReset ?: return
    val enabled = !state.busy && state.foreground
    Page(foot = {
        when (view.stage) {
            CardResetStage.IDENTIFY -> Primary(if (view.waitingForTap) "等待贴卡" else "贴卡识别",
                enabled = enabled && !view.waitingForTap && nfc.availability == NfcAvailability.ENABLED, onClick = flow::waitForTap)
            CardResetStage.CONFIRM -> Primary("开始恢复出厂", enabled = enabled && view.backupConfirmed, onClick = flow::confirm)
            CardResetStage.ROUNDS, CardResetStage.VERIFY -> Primary(
                when { view.waitingForTap -> "等待贴卡"; !view.removed -> "请先移开卡片"; view.stage == CardResetStage.VERIFY -> "贴卡检查结果"; else -> "继续第 ${view.rounds + 1} / 5 次" },
                enabled = enabled && view.removed && !view.waitingForTap && nfc.availability == NfcAvailability.ENABLED, onClick = flow::waitForTap)
            CardResetStage.RESULT -> Primary("初始化这张卡", enabled = enabled && view.removed) { session.initializeAfterReset(words) }
            CardResetStage.STOPPED -> Unit
        }
        Quiet("结束并退出", enabled = state.foreground, onClick = session::requestEnd)
    }) {
        Kicker(when (view.stage) {
            CardResetStage.IDENTIFY -> "重置卡片 / 01 识别"
            CardResetStage.CONFIRM -> "重置卡片 / 02 确认备份"
            CardResetStage.ROUNDS -> "重置卡片 / 03 五轮操作"
            CardResetStage.VERIFY -> "重置卡片 / 04 只读核实"
            CardResetStage.RESULT -> "重置卡片 / 状态已读回"
            CardResetStage.STOPPED -> "重置卡片 / 已停止"
        })
        when (view.stage) {
            CardResetStage.IDENTIFY -> {
                Title("重置卡片")
                HintCard("恢复出厂会清除卡内钱包、PIN 和标签，已执行的操作无法撤销。", kind = HintKind.DANGER)
                Sub("先贴卡识别。此时只读取状态，不会清除内容，也不会发送 PIN。")
                Tiny("请只准备一张无资金测试卡，并将其他卡移离手机。仅支持当前兼容版本，未开启 2FA。")
            }
            CardResetStage.CONFIRM -> {
                Title("确认清除卡片")
                HintCard("原钱包和 PIN 将被清除，操作无法撤销。恢复旧钱包需要原助记词及使用过的 passphrase。", kind = HintKind.DANGER)
                Row(Modifier.fillMaxWidth().toggleable(view.backupConfirmed, enabled = enabled,
                    role = Role.Checkbox, onValueChange = flow::setBackupConfirmed), verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(view.backupConfirmed, onCheckedChange = null, enabled = enabled)
                    Text("我已备份助记词及使用过的 passphrase", color = Ink)
                }
                Sub("无需输入旧 PIN。接下来需将同一张卡移开、贴回共 5 次。")
                Tiny("标签标识只用于防止普通误换卡，不能认证卡片身份。请一直使用刚才识别的卡。")
            }
            CardResetStage.ROUNDS -> {
                Title(when {
                    state.busy -> "保持贴合"
                    view.waitingForTap -> "贴回同一张卡"
                    !view.removed -> "请移开卡片"
                    else -> "可以继续下一轮"
                })
                SubtleCard {
                    Label("已完成 ${view.rounds} / 5 轮")
                    Progress(view.rounds / 5f)
                    Sub(if (state.busy) "正在执行，请保持卡片贴合。" else if (view.waitingForTap) "请贴回同一张卡。" else if (!view.removed) "请将卡片完全移开手机，等待移卡确认。" else "已确认移卡。点击继续，再贴回同一张卡。")
                }
                HintCard("每轮后都要移卡并主动继续。中途结束不会撤销已执行的操作。")
            }
            CardResetStage.VERIFY -> {
                Title(if (view.outcome == CardResetOutcome.RESET_REPORTED) "检查重置结果" else "需要检查卡片")
                HintCard(if (view.outcome == CardResetOutcome.RESET_REPORTED) "卡片已报告重置完成。请移开后重新贴卡，核实卡片已回到未设置状态。" else "操作结果尚未核实。接下来只读取卡片状态，不会重发重置命令。")
                if (!view.removed && !view.waitingForTap) Sub("请先将卡片完全移开手机。")
            }
            CardResetStage.RESULT -> {
                BigMark(Mark.OK)
                Title(if (view.alreadyBlank) "卡片尚未设置" else "恢复出厂完成")
                Sub(if (view.alreadyBlank) "这张卡已经是未设置状态，本次没有发送重置命令。" else "已重新读取卡片状态：未设置 PIN、没有种子、未开启 2FA。")
                Tiny("这是卡片返回的状态，不是物理完全擦除证明。")
                Sub("现在可以重新设置 PIN，并生成或导入助记词。")
                if (!view.removed) Tiny("请先移开卡片，再进入初始化。")
            }
            CardResetStage.STOPPED -> {
                BigMark(Mark.ALERT)
                Title("操作已停止")
                HintCard(cardResetOutcomeMessage(view.outcome))
            }
        }
        view.notice?.let { HintCard(it, kind = HintKind.DANGER) }
        if (view.waitingForTap) Sub(when (nfc.status) {
            NfcReaderStatus.UNAVAILABLE -> "此手机没有 NFC 硬件。"
            NfcReaderStatus.NFC_DISABLED -> "NFC 已关闭，请结束会话后开启 NFC。"
            NfcReaderStatus.UNSUPPORTED_TAG -> "当前标签不是 ISO-DEP 卡。"
            NfcReaderStatus.CONNECTION_FAILED -> "卡片连接失败，请结束会话后重新识别。"
            else -> "请将同一张卡贴近手机背部；本流程不发送 PIN。"
        })
        Tiny("仅用于无真实资金的内部测试。")
    }
}
