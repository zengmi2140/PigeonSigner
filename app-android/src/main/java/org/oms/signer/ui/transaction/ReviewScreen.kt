package org.oms.signer.ui.transaction

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.PaymentDestination
import org.oms.signer.bindings.ReviewSnapshot
import org.oms.signer.session.HostState
import org.oms.signer.session.SessionController
import org.oms.signer.ui.Action
import org.oms.signer.ui.Body
import org.oms.signer.ui.Heading

/** Presentation only. Amounts, categories, warnings and fee formatting come from core. */
fun reviewSummary(review: ReviewSnapshot): List<String> = buildList {
    add(if(review.network==AppNetwork.SIGNET) "测试网络 signet" else "比特币主网")
    add("输入 ${review.inputCount} 个 · 输出 ${review.outputCount} 个")
    if(review.lockTime!=0u)add("nLockTime ${review.lockTime}")
    add("手续费 ${review.feeSat} sat")
    add("估算费率 ${review.feeRate} sat/vB")
    for(warning in review.warnings)add(warning.message)
}

@Composable fun ReviewScreen(state: HostState, session: SessionController) {
    val review=state.review ?: return
    Heading("审核这笔交易")
    for(line in reviewSummary(review))Body(line)
    for(payment in review.payments) {
        HorizontalDivider()
        Text("付款输出 ${payment.output} · ${payment.kind}")
        Text("${payment.amountBtc} BTC",fontSize=22.sp)
        payment.ownReceiveIndex?.let {Body("本钱包收款地址 · 索引 $it；此输出按付款展示")}
        when(val destination=payment.destination) {
            is PaymentDestination.Address -> {
                Text(destination.address,fontFamily=FontFamily.Monospace)
                Action("逐字符核对付款输出 ${payment.output}",primary=false,
                    onClick={session.showTransactionAddress(destination.address)})
            }
            is PaymentDestination.Data -> {
                Body("OP_RETURN 数据（十六进制，保留全部字节）")
                Text(destination.bytes.joinToString(""){"%02x".format(java.util.Locale.ROOT,it.toInt() and 255)},fontFamily=FontFamily.Monospace)
            }
        }
    }
    for(change in review.change) {
        HorizontalDivider()
        Text("找零输出 ${change.output} · 索引 ${change.index}")
        Text("${change.amountBtc} BTC",fontSize=22.sp)
        Body("已由本钱包描述符验证")
        Text(change.address,fontFamily=FontFamily.Monospace)
        Action("逐字符核对找零输出 ${change.output}",primary=false,onClick={session.showTransactionAddress(change.address)})
    }
    HorizontalDivider()
    Body("请核对每个付款输出、完整地址、金额及全部警告后再确认。")
    Action(if(state.reviewConfirmed) "已确认当前交易" else "确认以上交易",enabled=!state.busy && !state.reviewConfirmed,
        onClick={session.confirmReview(review.sessionId,review.transactionId)})
    if(state.reviewConfirmed)Action("开始签名",enabled=!state.busy,
        onClick={session.startSigning(review.sessionId,review.transactionId)})
    Action("放弃交易，返回钱包",enabled=!state.busy,primary=false,onClick=session::discardTransaction)
}

@Composable fun AddressDetailScreen(address: String, onBack: () -> Unit) {
    Heading("逐字符核对地址")
    Body("从第 1 个字符开始，依次与桌面钱包核对。")
    Text(address,fontFamily=FontFamily.Monospace)
    for(start in address.indices step 4) {
        Row(Modifier.fillMaxWidth()) {
            for(index in start until minOf(start+4,address.length)) {
                Column(Modifier.weight(1f)) {
                    Text("第 ${index+1} 位",fontSize=12.sp)
                    Text(address[index].toString(),fontFamily=FontFamily.Monospace,fontSize=24.sp)
                }
            }
        }
    }
    Action("返回交易审核",primary=false,onClick=onBack)
}

@Composable fun RejectionScreen(state: HostState, session: SessionController) {
    Heading("拒绝这笔交易")
    state.rejection?.let {Body(it.reason);Body("原因代码：${it.code}")}
    Body("交易未签名。请在桌面钱包检查后重新扫描。")
    Action("返回钱包",enabled=!state.busy,onClick=session::discardTransaction)
}
