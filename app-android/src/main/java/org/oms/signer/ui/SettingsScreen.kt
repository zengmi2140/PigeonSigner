package org.oms.signer.ui

import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest
import java.util.Locale
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import org.oms.signer.R
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.i18n.AppLanguage
import org.oms.signer.i18n.AppLanguages
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletProfileStartupState

internal enum class SettingsPage(val title: String) {
    ROOT("设置"), USAGE("使用指南"), SAFETY("安全说明"), ABOUT("关于 Pigeon Signer"), LICENSES("开源许可");
    fun parent(): SettingsPage? = when (this) {
        ROOT -> null
        LICENSES -> ABOUT
        else -> ROOT
    }
}

/** Local preferences and help, without network access. */
@Composable internal fun SettingsScreen(
    page: SettingsPage,
    version: String,
    strictFeeVerification: Boolean,
    enabled: Boolean,
    onStrictFeeVerification: (Boolean) -> Unit,
    walletProfileState: WalletProfileStartupState?,
    homeNetwork: AppNetwork = AppNetwork.BITCOIN,
    canSwitchNetwork: Boolean = enabled,
    onSelectHomeNetwork: (AppNetwork) -> Unit = {},
    passwordToggleBusy: Boolean = false,
    passwordToggleError: String? = null,
    onTogglePasswordProtection: (Boolean) -> Unit = {},
    open: (SettingsPage) -> Unit,
) {
    Page(spacing = 12.dp) {
        when (page) {
            SettingsPage.ROOT -> {
                GroupLabel("安全与偏好")
                SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                    val passwordProtected = walletProfileState?.passwordProtectionEnabled == true
                    PreferenceRow(
                        icon = IconKind.SETTINGS_LOCK,
                        title = "密码保护",
                        subtitle = "启动或从后台返回时验证锁屏",
                    ) {
                        SettingsSwitch(
                            passwordProtected,
                            enabled && walletProfileState?.stage == WalletProfileStage.Open && !passwordToggleBusy,
                            onTogglePasswordProtection,
                        )
                    }
                    Hairline(46.dp)
                    PreferenceRow(
                        icon = IconKind.SHIELD_CHECK,
                        title = "严格手续费核验",
                        subtitle = "多输入交易缺少前序交易数据时拒绝签名",
                    ) {
                        SettingsSwitch(strictFeeVerification, enabled, onStrictFeeVerification)
                    }
                    Hairline(46.dp)
                    PreferenceRow(icon = IconKind.NETWORK, title = "比特币网络") {
                        Row(
                            Modifier.clip(AppShape.Pill).background(NeutralBg).padding(3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            NetworkSegment(
                                "主网",
                                homeNetwork == AppNetwork.BITCOIN,
                                BrandBlue,
                                canSwitchNetwork,
                                compact = true,
                            ) { onSelectHomeNetwork(AppNetwork.BITCOIN) }
                            NetworkSegment(
                                "Signet",
                                homeNetwork == AppNetwork.SIGNET,
                                WarningAccent,
                                canSwitchNetwork,
                                compact = true,
                            ) { onSelectHomeNetwork(AppNetwork.SIGNET) }
                        }
                    }
                    Hairline(46.dp)
                    LanguagePreferenceRow()
                }
                passwordToggleError?.let { HintCard(it, kind = HintKind.DANGER) }
                if (walletProfileState?.authenticationUnavailable == true) {
                    Tiny("系统认证暂不可用，请重试。")
                }
                GroupLabel("帮助与关于")
                SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                    PreferenceRow(
                        icon = IconKind.SETTINGS_LIST,
                        title = "使用指南",
                        subtitle = "四步完成离线准备、扫码核对与签名",
                        onClick = { open(SettingsPage.USAGE) },
                    )
                    Hairline(46.dp)
                    PreferenceRow(
                        icon = IconKind.SETTINGS_WARNING,
                        title = "安全说明",
                        subtitle = "设备要求、备份保管与风险责任",
                        onClick = { open(SettingsPage.SAFETY) },
                    )
                    Hairline(46.dp)
                    PreferenceRow(
                        icon = IconKind.PIGEON,
                        title = "关于 Pigeon Signer",
                        subtitle = "版本 $version · 安装包签名指纹自检",
                        brand = true,
                        onClick = { open(SettingsPage.ABOUT) },
                    )
                }
            }
            SettingsPage.USAGE -> {
                val steps = listOf(
                    Triple("1", "准备专用离线手机与硬件卡", "拔除 SIM 卡，开启飞行模式，关闭 Wi-Fi 与蓝牙；贴卡时开启 NFC。"),
                    Triple("2", "添加或临时使用钱包", "保存到「我的钱包」后可随时离线审核交易，也可仅单次临时使用。"),
                    Triple("3", "二维码传递数据", "先导出账户二维码至观察钱包，再扫码审核交易并贴卡签名。"),
                    Triple("4", "妥善保管纸质备份", "日常签名私钥始终留在硬件卡内；请将助记词与多签配置抄在纸上分开保管。"),
                )
                SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                    steps.forEachIndexed { index, (number, title, body) ->
                        if (index > 0) Hairline(34.dp)
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 13.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Text(
                                "$number.",
                                Modifier.width(22.dp).padding(top = 1.dp),
                                fontFamily = FontFamily.Monospace,
                                style = AppText.Body.copy(fontWeight = FontWeight.Bold),
                                color = DeepInk,
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(title, style = AppText.BodyStrong, color = DeepInk)
                                Text(body, style = AppText.Secondary, color = TextSecondary)
                            }
                        }
                    }
                }
            }
            SettingsPage.SAFETY -> {
                Sub("Pigeon Signer 是一款与观察钱包配合使用的比特币离线交易审核与签名工具。点按主题展开阅读。")
                safetyTopics.forEachIndexed { index, topic ->
                    Disclosure(
                        topic.title,
                        topic.paragraphs,
                        initiallyOpen = index == 0,
                        strongTitle = true,
                    )
                }
            }
            SettingsPage.ABOUT -> {
                val context = LocalContext.current
                val certFingerprint = remember(context) { apkSigningSha256(context) }
                SubtleCard {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            Modifier.size(60.dp).clip(RoundedCornerShape(16.dp)).background(Color.Black),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(painterResource(R.drawable.brand_pigeon), contentDescription = null, modifier = Modifier.size(60.dp))
                        }
                        Text("Pigeon Signer", style = AppText.H1, color = DeepInk)
                        Sub("与观察钱包配合使用，通过二维码离线传递账户与交易。", center = true)
                    }
                }
                SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                    KeyValue("版本", version, mono = false)
                    Hairline()
                    KeyValue("开源许可", "MIT / Apache-2.0", mono = false)
                }
                SubtleCard {
                    Text("安装包签名证书指纹（SHA-256）", style = AppText.Secondary, color = TextTertiary)
                    CertificateFingerprint(certFingerprint)
                }
                SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                    PreferenceRow(
                        icon = IconKind.LIST,
                        title = "开源许可",
                        subtitle = "查看第三方组件与品牌标志声明",
                        onClick = { open(SettingsPage.LICENSES) },
                    )
                }
            }
            SettingsPage.LICENSES -> LicenseContents()
        }
    }
}

@Composable private fun GroupLabel(text: String) {
    Text(
        text,
        Modifier.fillMaxWidth().padding(start = 4.dp),
        style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold),
        color = TextTertiary,
    )
}

/** One inset row: 34dp icon well, title, optional subtitle and a trailing control. */
@Composable private fun PreferenceRow(
    icon: IconKind,
    title: String,
    subtitle: String? = null,
    brand: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = { Icon(IconKind.CHEVRON, Color(0xff94a3b8), size = 18.dp) },
) {
    Row(
        Modifier.fillMaxWidth()
            .then(
                if (onClick != null) Modifier.clip(AppShape.Control)
                    .clickable(role = Role.Button, onClick = onClick)
                    .semantics { contentDescription = title }
                else Modifier,
            )
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(34.dp).clip(AppShape.Small)
                .background(if (brand) Color.Black else IconWellBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, if (brand) Color.White else DeepInk, size = if (brand) 34.dp else 15.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = AppText.BodyStrong, color = DeepInk)
            subtitle?.let { Text(it, style = AppText.Caption, color = TextTertiary) }
        }
        trailing()
    }
}

@Composable private fun LanguagePreferenceRow() {
    var open by remember { mutableStateOf(false) }
    BackHandler(enabled = open) { open = false }
    val context = LocalContext.current
    val activity = LocalActivity.current
    val selected = remember(context) { AppLanguages.current(context) }
    var saveFailed by remember { mutableStateOf(false) }
    PreferenceRow(icon = IconKind.GLOBE, title = stringResource(R.string.settings_language_title), onClick = { open = !open }) {
        Box {
            Box(
                Modifier.clip(AppShape.Control)
                    .background(IconWellBg)
                    .border(1.dp, Hair, AppShape.Control)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(selected.nativeName, style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold), color = DeepInk)
                    Box(Modifier.rotate(if (open) 180f else 0f)) {
                        Icon(IconKind.CHEVRON_DOWN, TextTertiary, size = 14.dp)
                    }
                }
            }
            DropdownMenu(
                expanded = open,
                onDismissRequest = { open = false },
                properties = PopupProperties(focusable = false),
                modifier = Modifier.width(196.dp),
                shape = RoundedCornerShape(16.dp),
                containerColor = SurfaceWhite,
            ) {
                val choices = if (AppLanguages.enabled) AppLanguage.entries
                    else listOf(AppLanguage.SIMPLIFIED_CHINESE, AppLanguage.ENGLISH)
                for (language in choices) {
                    val active = language == selected
                    val available = AppLanguages.enabled || active
                    DropdownMenuItem(
                        text = {
                            Text(
                                language.nativeName,
                                fontSize = 13.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) BrandBlue else if (available) DeepInk else TextTertiary,
                            )
                        },
                        trailingIcon = {
                            if (active) {
                                Icon(IconKind.CHECK, BrandBlue, size = 16.dp)
                            } else if (!available) {
                                Text(
                                    stringResource(R.string.settings_language_pending),
                                    Modifier.clip(AppShape.Pill).background(NeutralBg).padding(horizontal = 7.dp, vertical = 2.dp),
                                    style = AppText.Caption.copy(fontWeight = FontWeight.SemiBold),
                                    color = TextTertiary,
                                )
                            }
                        },
                        modifier = if (active) Modifier.padding(horizontal = 6.dp)
                            .clip(RoundedCornerShape(10.dp)).background(InfoBg) else Modifier,
                        enabled = available,
                        onClick = {
                            open = false
                            if (AppLanguages.enabled) {
                                saveFailed = !AppLanguages.select(context, language)
                                // Framework locale changes recreate the activity on API 33+.
                                if (!saveFailed && !active && Build.VERSION.SDK_INT < 33) activity?.recreate()
                            }
                        },
                    )
                }
            }
        }
    }
    if (saveFailed) HintCard(stringResource(R.string.settings_language_save_error), kind = HintKind.DANGER)
}

@Composable private fun CertificateFingerprint(fingerprint: String?) {
    Box(
        Modifier.fillMaxWidth().clip(AppShape.Small).background(IconWellBg).padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        if (fingerprint == null) {
            Text("未能读取签名证书", style = AppText.Secondary, color = TextTertiary)
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (row in fingerprint.chunked(16)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (group in row.chunked(4)) {
                            Text(
                                group,
                                Modifier.weight(1f),
                                fontFamily = FontFamily.Monospace,
                                style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold),
                                color = DeepInk,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
        }
    }
}

private data class LicenseSection(val owners: String, val text: String)
private data class LicenseRead(val sections: List<LicenseSection>, val incomplete: Boolean)

@Composable private fun LicenseContents() {
    val context = LocalContext.current
    val read = remember(context) {
        val sections = mutableListOf<LicenseSection>()
        var incomplete = false
        try {
            val index = org.json.JSONObject(context.assets.open("licenses/index.json").bufferedReader().use { it.readText() })
            val owners = linkedMapOf<String, MutableList<String>>()
            for (kind in listOf("rust", "maven")) {
                val entries = index.getJSONArray(kind)
                for (position in 0 until entries.length()) {
                    val entry = entries.getJSONObject(position)
                    val owner = if (kind == "rust") entry.getString("crate") + " " + entry.getString("version") else entry.getString("artifact")
                    val notices = entry.getJSONArray("notices")
                    for (file in 0 until notices.length()) owners.getOrPut(notices.getString(file)) { mutableListOf() }.add(owner)
                }
            }
            val additional = index.getJSONArray("additional_notices")
            for (position in 0 until additional.length()) {
                val path = additional.getString(position)
                owners.getOrPut(path) { mutableListOf() }.add(path.substringAfterLast('/'))
            }
            owners.getOrPut(index.getString("apache_license")) { mutableListOf() }.add("Apache-2.0")
            owners.forEach { (path, names) ->
                try {
                    sections.add(LicenseSection(names.distinct().joinToString(" / "), context.assets.open("licenses/$path").bufferedReader().use { it.readText() }))
                } catch (_: Exception) { incomplete = true }
            }
            sections.add(LicenseSection("MPL 对应源码", index.getString("mpl_source")))
        } catch (_: Exception) { incomplete = true }
        cardBrandNotices.forEach { (owner, notice) -> sections.add(LicenseSection(owner + " 品牌标志", notice)) }
        LicenseRead(sections, incomplete)
    }
    if (read.incomplete) HintCard("部分许可声明未能读取。请使用相同源码版本的 THIRD_PARTY_NOTICES.md 核对，不要将缺失视作已提供完整声明。", kind = HintKind.WARNING)
    read.sections.forEachIndexed { index, section ->
        val items = remember(section.owners) { section.owners.split(" / ") }
        val primaryTitle = remember(items) {
            if (items.size <= 2) section.owners else "${items[0]} 等 ${items.size} 个组件"
        }
        var open by remember(section.owners) { mutableStateOf(index == 0) }
        SubtleCard(
            spacing = 6.dp,
            contentPadding = PaddingValues(horizontal = 15.dp, vertical = 4.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clip(AppShape.Control).clickable(role = Role.Button) { open = !open }
                    .semantics {
                        contentDescription = primaryTitle
                        stateDescription = if (open) "已展开" else "已收起"
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    primaryTitle,
                    Modifier.weight(1f),
                    style = AppText.Body.copy(fontWeight = FontWeight.SemiBold),
                    color = DeepInk,
                )
                DisclosureChevron(open)
            }
            if (open) {
                Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (items.size > 2) {
                        Tiny("适用组件：${section.owners}")
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(AppShape.Small)
                            .background(IconWellBg)
                            .padding(12.dp),
                    ) {
                        Text(
                            section.text.trim(),
                            style = AppText.Caption.copy(fontFamily = FontFamily.Monospace),
                            color = TextPrimary,
                        )
                    }
                }
            }
        }
    }
}

internal data class SafetyTopic(
    val title: String,
    val paragraphs: List<String>,
)

internal const val SAFETY_INTRO =
    "Pigeon Signer 是一款与观察钱包配合使用的比特币离线交易审核与签名工具。使用前，请阅读以下说明，了解应用的能力、限制以及你需要自行承担的风险。"

internal val safetyTopics = listOf(
    SafetyTopic(
        title = "1 · 使用专用离线设备",
        paragraphs = listOf(
            "请在来源可信、状态可信的专用离线手机上使用本软件。拔除 SIM 卡，开启飞行模式，关闭 Wi-Fi 与蓝牙；与联网设备之间仅通过二维码交换数据。使用卡片功能时，按操作提示开启 NFC。",
            "不要在日常联网手机上初始化或恢复写入卡片。请勿在处理秘密信息或签名时连接其他设备的 USB 数据接口，或启用无线调试。",
            "离线不等于设备可信。本应用只能检查部分系统连接设置，不能证明无线硬件已关闭，也无法确认系统或本应用未遭篡改。来源不明的安装包、不可信的系统或被修改的设备，都可能破坏应用的安全边界。",
            "若设备、系统或应用被攻破，助记词和私钥可能泄露，交易信息可能显示错误，签名也可能授权非预期交易。",
        ),
    ),
    SafetyTopic(
        title = "2 · 硬件卡安全边界",
        paragraphs = listOf(
            "日常派生与签名时，私钥始终留在 Satochip / Keycard 硬件卡安全元件内，不向手机导出；但交易解析、地址展示和人工审核仍依赖手机。若手机被攻破，卡片可能按照被篡改的请求签署非预期交易。",
            "初始化或恢复写入卡片时，助记词的生成或输入、备份展示及写卡操作仍会短暂经过手机内存。初始化过程同样需要可信的离线设备和操作环境。",
        ),
    ),
    SafetyTopic(
        title = "3 · 核验每次交易",
        paragraphs = listOf(
            "本应用会检查交易结构，并在具备完整钱包配置时核验输入与找零归属，但无法判断一笔付款是否符合你的真实意图。",
            "每次签名前，请逐项核对：\n• 当前网络、钱包和账户是否正确。\n• 每笔付款的完整收款地址。\n• 每笔付款的金额。\n• 交易手续费及页面显示的其他风险提示。",
            "请依据独立确认的收款信息核对交易，不要只与生成交易的观察钱包相互比对。联网设备或观察钱包被攻破时，其显示的收款信息与生成的交易可能同时被替换。",
            "收款时，也请使用本机地址核验功能确认收款地址。不要仅凭观察钱包显示的地址收款。",
            "重复签名与手续费风险：某些多输入隔离见证 v0 交易缺少完整的前序交易信息，输入金额与手续费无法密码学核验。此时审核页会明确降级显示为「手续费未核验」，且当前会话内禁止对同一未核验交易重复签名。如观察钱包在返回钱包主页、重新进入或跨多签设备后仍要求为同一组输入重复签名，请先查明原因，不要反复授权。可在首页「设置」开启「严格手续费核验」强制要求前序交易，或在单签时优先选用可锁定全部输入金额的 Taproot（P2TR）。",
            "签名、广播与确认：本应用不广播交易。签名成功只表示生成了签名，不表示付款符合你的意图，也不表示交易已经广播或获得确认。有效签名交付给观察钱包或其他人后，可能被用于广播交易。退出应用、清空离开或删除应用，都不能使已经交付的签名失效。本应用无法撤销已确认的链上交易。",
        ),
    ),
    SafetyTopic(
        title = "4 · 妥善保管完整恢复资料",
        paragraphs = listOf(
            "本应用不托管资金，也不提供云端备份或找回服务。日常签名仅读取公开钱包信息并可加密保存在本机，公开信息不能替代完整的纸质恢复备份。",
            "请根据实际使用方式保存恢复资料：\n• 纸质助记词备份。不要拍照上传、存入联网云盘或发送给他人。\n• 所用密码短语。密码短语不包含在助记词中，必须另行可靠备份。遗忘后，本应用无法找回对应钱包。\n• 多签钱包完整配置。包括签名门限、共同签名者的公开账户与派生信息等。仅有单卡助记词，未必足以恢复多签钱包。\n• 必要的账户信息。建议记录网络、地址类型、账户编号、派生路径与主密钥指纹，便于恢复时核对。",
            "输入错误的密码短语，也可能生成一个有效但不同的钱包。应用无法判断哪个钱包才是你原本想使用的钱包，请核对指纹和已知收款地址。",
            "请将备份与手机、卡片分开保管，并实际演练从备份恢复及核对收款地址。仅完成抄写或应用内备份校验，不代表已经验证完整恢复流程。",
            "公开账户信息和多签配置虽然不能直接用于签名，仍可能暴露地址、余额及交易关联，请按隐私信息保管。",
        ),
    ),
    SafetyTopic(
        title = "5 · 卡片来源、PIN 与不可逆操作",
        paragraphs = listOf(
            "本应用目前不验证卡片的出厂证书或来源。成功读取卡片、显示指纹或核对本次使用内身份一致，都不代表已经认证卡片为正品。",
            "首次发送 PIN 时，存在被近距离主动攻击者截获的风险；当前卡片通道响应也缺少完整性认证。请使用来源可信、型号及版本受支持的卡片，并在可信环境中操作。",
            "PIN 与卡片丢失：请妥善保管 PIN，不要猜测或反复尝试未知 PIN。错误次数可能触发卡内限制并导致卡片锁定。若本机「我的卡片」已保存的 Keycard 发生 PIN 锁定且你保留了 12 位 PUK 解锁码，可前往「卡片工具 → 我的卡片」进入对应卡片详情重设 PIN（未保存在本机的已锁定卡片不支持直接从此入口解锁）；Satochip 协议不支持 PUK 解锁，卡片丢失、损坏或锁定后须使用完整助记词备份恢复或重置卡片。持有卡片和有效 PIN 的人可能具备签名能力，请分别保护。",
            "初始化与重置卡片：初始化会修改卡片状态；重置卡片会清除卡片中的钱包和相关设置。请在执行前确认目标卡片，并确保已有可用备份。",
            "重置卡片不能找回资金。如果清除了唯一可用的密钥且没有完整备份，对应资金可能永久无法使用。",
            "写卡或重置过程中发生中断时，操作可能已经生效。取消流程、退出应用或移开卡片，不能撤销卡片上已经执行的命令。结果未知时，请保留备份并按应用提示核实状态，不要盲目重复写入或清除。",
        ),
    ),
    SafetyTopic(
        title = "6 · 多签验证限制",
        paragraphs = listOf(
            "多签钱包需要正确、完整的共同签名者配置。",
            "未导入并确认完整多签配置时，本应用只能执行有限验证，不能确认完整钱包归属、全部共同签名者或找零归属。此时所有输出按对外付款审核。",
            "「疑似找零」只表示存在匹配线索，不代表已经验证为你的找零。请勿凭该标记跳过地址和金额核验。",
            "即使完整配置已通过应用检查，也仍需由你确认共同签名者、签名门限及配置来源符合预期。多签只分散签名权限，不能消除设备被攻破、配置错误、备份丢失或共同签名者失误等风险。",
        ),
    ),
    SafetyTopic(
        title = "7 · 内存清理与退出边界",
        paragraphs = listOf(
            "不持久化存储秘密，不代表秘密从未进入手机内存，也不代表使用后所有副本都能被证明已彻底擦除。",
            "本应用会清理应用可控的秘密缓冲，但无法保证系统、编译器、相机或底层组件留下的所有副本均已擦除。能够读取设备内存的攻击者仍可能获取敏感信息。",
            "处理助记词等密钥材料时，切换应用、锁屏或失去窗口焦点会清理并退出当前会话。处理卡片 PIN 或 PUK 时，切出或熄屏会清除待用凭据并退回安全步骤。若操作已发给卡片，请按返回后的提示核对结果。",
            "卡片初始化成功并完成规定的清理后，应用会退出当前秘密会话进程并显示完成页，之后返回首页。此时仍不能保证所有系统或底层副本均已擦除；后续签名需要重新输入 PIN 并授权。",
        ),
    ),
    SafetyTopic(
        title = "8 · 使用风险与责任",
        paragraphs = listOf(
            "本应用无法消除软件缺陷、设备故障、系统被攻破、恶意交易、备份泄露或丢失、配置错误及操作失误等风险，也不能保证避免资产损失。",
            "本应用不提供资金托管、赔付或恢复保证，开发者与贡献者无法替你找回丢失的恢复资料，也无法撤销已经确认的链上交易。",
            "使用本软件的风险请自行承担。对于因使用本软件造成的资金损失或其他损害，开发者与贡献者不承担责任。若无法接受，请勿使用。",
        ),
    ),
)

/** Lowercase-free uppercase SHA-256 of the signing certificate, 64 hex characters. */
@Suppress("DEPRECATION")
private fun apkSigningSha256(context: android.content.Context): String? = runCatching {
    val pm = context.packageManager
    val certs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val signingInfo = info.signingInfo ?: return null
        if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners else signingInfo.signingCertificateHistory
    } else {
        pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
    }
    val certBytes = certs?.firstOrNull()?.toByteArray() ?: return null
    val digest = MessageDigest.getInstance("SHA-256").digest(certBytes)
    digest.joinToString("") { "%02X".format(Locale.ROOT, it) }
}.getOrNull()

@Composable private fun SettingsSwitch(checked: Boolean, enabled: Boolean, onToggle: (Boolean) -> Unit) {
    Switch(
        checked = checked,
        onCheckedChange = onToggle,
        enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedThumbColor = SurfaceWhite,
            checkedTrackColor = BrandBlue,
            uncheckedThumbColor = SurfaceWhite,
            uncheckedTrackColor = Line,
            uncheckedBorderColor = Color.Transparent,
        ),
    )
}
