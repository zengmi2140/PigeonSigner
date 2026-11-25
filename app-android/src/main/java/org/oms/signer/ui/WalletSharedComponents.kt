package org.oms.signer.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.AddressMatch
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.ImportedMultisigView
import org.oms.signer.bindings.PolicyCosignerView
import org.oms.signer.bindings.inspectMultisig
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.qr.QrPlayer

/**
 * Shared receive/change address list with segmented chain switcher, two-digit zero-padded indices,
 * full-row tap target with 48dp QR button cue, and pagination footer.
 */
@Composable internal fun AddressListContent(
    chain: AddressChain,
    page: Int,
    rows: List<String>,
    pageSize: Int,
    pageCount: Int,
    enabled: Boolean = true,
    emptyPlaceholder: String? = null,
    onChainChange: (AddressChain) -> Unit,
    onPageChange: (Int) -> Unit,
    onShowQr: (Int) -> Unit,
) {
    val first = page * pageSize
    Segmented(listOf("收款地址", "找零地址"), if (chain == AddressChain.RECEIVE) 0 else 1, enabled = enabled) {
        onChainChange(if (it == 0) AddressChain.RECEIVE else AddressChain.CHANGE)
    }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        for ((offset, address) in rows.withIndex()) {
            val index = first + offset
            val formattedIndex = index.toString().padStart(2, '0')
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(enabled = enabled, role = Role.Button, onClickLabel = "显示地址 $index 二维码") {
                        onShowQr(index)
                    }
                    .semantics { contentDescription = "显示地址 $index 二维码" }
                    .padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    formattedIndex,
                    modifier = Modifier.width(28.dp),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp,
                    color = Faint,
                    textAlign = TextAlign.End,
                )
                GroupedAddress(address, Modifier.weight(1f), size = 14.sp)
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(PaperWhite)
                        .border(1.dp, Line, RoundedCornerShape(10.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(IconKind.QR, size = 18.dp)
                }
            }
        }
    }
    if (rows.isEmpty() && emptyPlaceholder != null) Tiny(emptyPlaceholder)
    Spacer(Modifier.height(12.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            Chip("上一页", enabled = enabled && page > 0) {
                onPageChange(page - 1)
            }
        }
        Text("$first – ${first + pageSize - 1}", fontSize = 13.sp, color = Mid)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
            Chip("下一页", enabled = enabled && page < pageCount - 1) {
                onPageChange(page + 1)
            }
        }
    }
}

@Composable internal fun AddressQrSheet(
    chain: AddressChain,
    index: Int,
    address: String,
    derivationPath: String,
    visible: Boolean,
    onDismiss: () -> Unit,
) {
    val chainNum = if (chain == AddressChain.RECEIVE) 0 else 1
    Sheet(onDismiss = onDismiss) {
        Label("${if (chain == AddressChain.RECEIVE) "收款" else "找零"}地址 · 索引 $index")
        if (visible) {
            AirmailFrame(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
                QrPlayer(
                    "address", null, address, 30, false, onFrame = {}, onFailure = {},
                    description = "地址二维码", height = minOf(240.dp, qrSize()),
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        GroupedAddress(address, Modifier.fillMaxWidth(), size = 14.sp, center = true)
        Tiny("$derivationPath/$chainNum/$index", center = true, mono = true)
        Spacer(Modifier.height(8.dp))
        Ghost("关闭", onClick = onDismiss)
    }
}

@Composable internal fun CosignerCard(cosigner: PolicyCosignerView, roleLabel: String? = null) {
    SubtleCard {
        roleLabel?.let { Label(it) }
        KeyValue("钱包指纹", cosigner.fingerprint)
        KeyValue("派生路径", cosigner.path)
        StackedMonoValue("账户 xpub", cosigner.xpub)
    }
}

@Composable internal fun AddressMatchCard(
    match: AddressMatch,
    walletName: String? = null,
    networkLabel: String? = null,
    networkTitle: String = "网络",
) {
    SubtleCard {
        walletName?.let { KeyValue("钱包", it, mono = false) }
        networkLabel?.let { KeyValue(networkTitle, it, mono = false) }
        KeyValue("地址类型", "${if (match.chain == AddressChain.RECEIVE) "收款" else "找零"}地址 · 索引 ${match.index}", mono = false)
        KeyValue("派生路径", match.path)
    }
    Spacer(Modifier.height(8.dp))
    Label("核验地址")
    GroupedAddress(match.address, Modifier.fillMaxWidth(), size = 15.sp)
}

internal fun inspectScannedMultisig(network: AppNetwork, result: PublicScanResult): ImportedMultisigView? {
    val text = when (result) {
        is PublicScanResult.PolicyText -> result.text
        is PublicScanResult.Address -> result.text
        else -> ""
    }
    val bytes = (result as? PublicScanResult.PolicyUrOutput)?.cbor ?: byteArrayOf()
    return runCatching { inspectMultisig(network, text, bytes) }.getOrNull()
}
