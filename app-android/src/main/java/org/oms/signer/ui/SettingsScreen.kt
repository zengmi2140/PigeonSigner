package org.oms.signer.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.session.WalletProfileAction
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
    @Suppress("UNUSED_PARAMETER") onWalletProfileAction: (WalletProfileAction) -> Unit = {},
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
                Label("安全与环境")
                SubtleCard {
                    val passwordProtected = walletProfileState?.passwordProtectionEnabled == true
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("密码保护", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = DeepInk)
                            Tiny("开启后打开应用或返回前台时验证手机锁屏")
                        }
                        StrictFeeSwitch(
                            passwordProtected,
                            enabled && walletProfileState?.stage == WalletProfileStage.Open && !passwordToggleBusy,
                            onTogglePasswordProtection,
                        )
                    }
                    passwordToggleError?.let {
                        Spacer(Modifier.height(4.dp))
                        HintCard(it, kind = HintKind.DANGER)
                    }
                    if (walletProfileState?.authenticationUnavailable == true) {
                        Spacer(Modifier.height(4.dp))
                        Tiny("系统认证暂不可用，请重试。")
                    }
                    Divider()
                    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("比特币网络", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = DeepInk)
                            Tiny("切换后首页钱包列表及扫码导入均使用对应网络")
                        }
                        Row(
                            Modifier.clip(RoundedCornerShape(18.dp)).background(Soft).padding(2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            NetworkSegment(
                                "比特币主网（默认）",
                                homeNetwork == AppNetwork.BITCOIN,
                                AirmailBlue,
                                canSwitchNetwork,
                            ) { onSelectHomeNetwork(AppNetwork.BITCOIN) }
                            NetworkSegment(
                                "Signet 测试网",
                                homeNetwork == AppNetwork.SIGNET,
                                SignetOchre,
                                canSwitchNetwork,
                            ) { onSelectHomeNetwork(AppNetwork.SIGNET) }
                        }
                    }
                    Divider()
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("严格手续费核验", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = DeepInk)
                            Tiny("拒绝缺少前序交易的多输入二维码")
                        }
                        StrictFeeSwitch(strictFeeVerification, enabled, onStrictFeeVerification)
                    }
                    Tiny("开启后多输入隔离见证交易必须携带完整前序交易，可能会拒绝 Sparrow、BlueWallet、Nunchuk 导出的精简二维码；关闭时保留兼容并对未核验交易显式提示。单签优先推荐使用 Taproot（P2TR）。")
                    Divider()
                    KeyValue("语言", "简体中文", mono = false)
                }
                Spacer(Modifier.height(4.dp))
                Label("帮助与安全")
                SubtleCard {
                    ListRow(IconKind.LIST, "使用指南", "四步完成离线准备、扫码核对与交易签名") { open(SettingsPage.USAGE) }
                    Divider()
                    ListRow(IconKind.WARNING, "安全说明", "设备要求、备份保管、卡片边界与风险责任") { open(SettingsPage.SAFETY) }
                }
                Spacer(Modifier.height(4.dp))
                Label("关于")
                SubtleCard {
                    ListRow(IconKind.MAIL, "关于 Pigeon Signer", "版本 $version · 开源许可与品牌声明") { open(SettingsPage.ABOUT) }
                }
            }
            SettingsPage.USAGE -> {
                Sub("只需四步，把一台闲置手机变成安全的比特币离线签名器。")
                UsageStepCard(
                    step = "1",
                    title = "1 · 准备专用离线手机",
                    body = "使用来源可信、相机正常的专用手机。拔除 SIM 卡，开启飞行模式，关闭 Wi-Fi 与蓝牙；使用硬件卡片还需要开启 NFC。",
                )
                UsageStepCard(
                    step = "2",
                    title = "2 · 选择钱包方式",
                    body = "硬件卡片通过贴卡签名，日常私钥不离开卡片；临时使用模式只在本次会话载入助记词，退出即自动清空。",
                )
                UsageStepCard(
                    step = "3",
                    title = "3 · 二维码传递数据",
                    body = "先将账户二维码导入电脑或手机观察钱包，再扫描待签名交易。在本机核对收款地址、金额与手续费后签名，并将签名二维码传回广播。",
                )
                UsageStepCard(
                    step = "4",
                    title = "4 · 离开自动清理与备份",
                    body = "载入秘密或钱包后，切出应用、锁屏或离开钱包都会立即清空内存。请务必将助记词、密码短语与多签配置写在纸上妥善保管。",
                )
            }
            SettingsPage.SAFETY -> {
                SettingsSafetyContents()
            }
            SettingsPage.ABOUT -> {
                SubtleCard {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PigeonArt(Modifier.size(84.dp))
                        Text("Pigeon Signer", style = AppText.H1.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Serif), color = DeepInk)
                        Sub("与联网观察钱包配合使用，在联网设备与离线签名设备之间，用二维码安全传递账户与交易。")
                    }
                    Divider()
                    KeyValue("版本", version, mono = false)
                    KeyValue("许可", "MIT / Apache-2.0", mono = false)
                }
                SubtleCard {
                    ListRow(IconKind.LIST, "开源许可", "查看随应用提供的第三方组件与品牌声明", onClick = { open(SettingsPage.LICENSES) })
                }
                Tiny("Satochip 与 Keycard 标志归各自品牌方所有，使用其官方图形仅为识别产品，不表示合作或背书。")
            }
            SettingsPage.LICENSES -> LicenseContents()
        }
    }
}

@Composable private fun UsageStepCard(step: String, title: String, body: String) {
    SubtleCard {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(32.dp).clip(CircleShape).background(Soft),
                contentAlignment = Alignment.Center,
            ) {
                Text(step, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = DeepInk)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = DeepInk)
                Sub(body)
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
    Sub("点选组件查看随应用提供的完整许可与声明。")
    var expanded by remember { mutableStateOf<Int?>(null) }
    read.sections.forEachIndexed { index, section ->
        val items = remember(section.owners) { section.owners.split(" / ") }
        val primaryTitle = remember(items) {
            if (items.size <= 2) section.owners else "${items[0]} 等 ${items.size} 个组件"
        }
        val subtitle = if (expanded == index) "收起声明" else "查看声明"
        SubtleCard {
            ListRow(
                IconKind.LIST,
                primaryTitle,
                subtitle,
                onClick = { expanded = if (expanded == index) null else index },
            )
            if (items.size > 2 && expanded != index) {
                Tiny(section.owners)
            }
            if (expanded == index) {
                Divider()
                if (items.size > 2) {
                    Tiny("适用组件：${section.owners}")
                }
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(Soft)
                        .padding(12.dp)
                ) {
                    Text(
                        section.text.trim(),
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Ink,
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable private fun SettingsSafetyContents() {
    val headings = listOf("使用专用离线设备", "种子模式与卡片模式", "核验每次交易", "妥善保管完整恢复资料",
        "卡片来源、PIN 与不可逆操作", "多签验证限制", "内存清理与会话结束", "使用风险与责任")
    val anchors = remember { List(headings.size) { BringIntoViewRequester() } }
    val scope = rememberCoroutineScope()
    SubtleCard {
        Label("快速跳转目录")
        headings.forEachIndexed { index, heading ->
            if (index > 0) Divider()
            ListRow(IconKind.LIST, heading, onClick = { scope.launch { anchors[index].bringIntoView() } })
        }
    }
    SafetyDetails { index, text ->
        Box(
            Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .bringIntoViewRequester(anchors[index])
                .clip(RoundedCornerShape(10.dp))
                .background(Soft)
                .border(1.dp, Line, RoundedCornerShape(10.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Text(text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = DeepInk)
        }
    }
}

@Composable internal fun SafetyDetails(sectionHeading: @Composable (Int, String) -> Unit = { _, text -> Label(text) }) {
    Sub("Pigeon Signer 是一款与联网钱包配合使用的比特币离线交易审核与签名工具。使用前，请阅读以下说明，了解应用的能力、限制以及你需要自行承担的风险。")
    sectionHeading(0, "1 · 使用专用离线设备")
    Sub("请在来源可信、状态可信的专用离线手机上使用本软件。拔除 SIM 卡，开启飞行模式，关闭 Wi-Fi 与蓝牙；与联网设备之间仅通过二维码交换数据。使用卡片功能时，按操作提示开启 NFC。")
    Sub("不要在日常联网手机上导入助记词或初始化卡片。请勿在处理秘密信息或签名时连接其他设备的 USB 数据接口，或启用无线调试。")
    Sub("离线不等于设备可信。本应用只能检查部分系统连接设置，不能证明无线硬件已关闭，也无法确认系统或本应用未遭篡改。来源不明的安装包、不可信的系统或被修改的设备，都可能破坏应用的安全边界。")
    Sub("若设备、系统或应用被攻破，助记词和私钥可能泄露，交易信息可能显示错误，签名也可能授权非预期交易。")
    sectionHeading(1, "2 · 种子模式与卡片模式")
    Sub("种子模式会在手机内存中处理种子和私钥。手机被攻破时，这些秘密可能被读取。")
    Sub("卡片模式在日常派生与签名时不向手机导出私钥，但交易解析和审核仍依赖手机。私钥不离开卡片，不代表手机被攻破后仍能安全签名。卡片可能按照被篡改的请求签署非预期交易。")
    Sub("初始化卡片时，种子的生成或导入、备份展示及写卡操作仍涉及手机内存。初始化过程同样需要可信的离线设备和操作环境。")
    sectionHeading(2, "3 · 核验每次交易")
    Sub("本应用会检查交易结构，并在具备完整钱包配置时核验输入与找零归属，但无法判断一笔付款是否符合你的真实意图。")
    Sub("每次签名前，请逐项核对：\n• 当前网络、钱包和账户是否正确。\n• 每笔付款的完整收款地址。\n• 每笔付款的金额。\n• 交易手续费及页面显示的其他风险提示。")
    Sub("请依据独立确认的收款信息核对交易，不要只与生成交易的联网钱包相互比对。联网设备或钱包软件被攻破时，其显示的收款信息与生成的交易可能同时被替换。")
    Sub("收款时，也请使用本机地址核验功能确认收款地址。不要仅凭联网钱包显示的地址收款。")
    Label("重复签名与手续费风险")
    Sub("某些多输入隔离见证 v0 交易缺少完整的前序交易信息，输入金额与手续费无法密码学核验。此时审核页会明确降级显示为“电脑申报手续费（未核验）”，且同一会话内禁止对同一未核验交易重复签名。")
    Sub("如联网或观察钱包在跨次重启后仍要求为同一组输入重复签名，请先查明原因，不要反复授权。可在首页「设置」开启「严格手续费核验」强制要求前序交易，或在单签时优先选用可锁定全部输入金额的 Taproot（P2TR）。")
    Label("签名、广播与确认")
    Sub("本应用不广播交易。签名成功只表示生成了签名，不表示付款符合你的意图，也不表示交易已经广播或获得确认。")
    Sub("有效签名交付给联网钱包或其他人后，可能被用于广播交易。退出应用、结束会话或删除应用，都不能使已经交付的签名失效。本应用无法撤销已确认的链上交易。")
    sectionHeading(3, "4 · 妥善保管完整恢复资料")
    Sub("本应用不托管资金，也不提供云端备份或找回服务。助记词和种子只在当前会话使用。公开钱包信息可加密保存在本机，不能替代完整的恢复备份。")
    Sub("请根据实际使用方式保存恢复资料：")
    Sub("• 助记词或种子备份。SeedQR 同样包含敏感种子信息，应像助记词一样保护。不要拍照上传、存入联网云盘或发送给他人。")
    Sub("• 所用密码短语。密码短语不包含在助记词中，必须另行可靠备份。遗忘后，本应用无法找回对应钱包。")
    Sub("• 多签钱包完整配置。包括签名门限、共同签名者的公开账户与派生信息等。仅有本机助记词，未必足以恢复多签钱包。")
    Sub("• 必要的账户信息。建议记录网络、地址类型、账户编号、派生路径与主密钥指纹，便于恢复时核对。")
    Sub("输入错误的密码短语，也可能生成一个有效但不同的钱包。应用无法判断哪个钱包才是你原本想使用的钱包，请核对指纹和已知收款地址。")
    Sub("请将备份与手机、卡片分开保管，并实际演练从备份恢复及核对收款地址。仅完成抄写或应用内备份校验，不代表已经验证完整恢复流程。")
    Sub("公开账户信息和多签配置虽然不能直接用于签名，仍可能暴露地址、余额及交易关联，请按隐私信息保管。")
    sectionHeading(4, "5 · 卡片来源、PIN 与不可逆操作")
    Sub("本应用目前不验证卡片的出厂证书或来源。成功读取卡片、显示指纹或核对会话内身份一致，都不代表已经认证卡片为正品。")
    Sub("首次发送 PIN 时，存在被近距离主动攻击者截获的风险；当前卡片通道响应也缺少完整性认证。请使用来源可信、型号及版本受支持的卡片，并在可信环境中操作。")
    Label("PIN 与卡片丢失")
    Sub("请妥善保管 PIN，不要猜测或反复尝试未知 PIN。错误次数可能触发卡内限制并导致卡片锁定。")
    Sub("本应用不提供 PIN 找回或解锁恢复能力。卡片丢失、损坏或 PIN 锁定后，需要使用完整备份恢复钱包。持有卡片和有效 PIN 的人可能具备签名能力，请分别保护。")
    Label("初始化与恢复出厂")
    Sub("初始化会修改卡片状态；恢复出厂会清除卡片中的钱包和相关设置。请在执行前确认目标卡片，并确保已有可用备份。")
    Sub("恢复出厂不能找回资金。如果清除了唯一可用的密钥且没有完整备份，对应资金可能永久无法使用。")
    Sub("写卡或重置过程中发生中断时，操作可能已经生效。取消流程、退出应用或移开卡片，不能撤销卡片上已经执行的命令。结果未知时，请保留备份并按应用提示核实状态，不要盲目重复写入或清除。")
    sectionHeading(5, "6 · 多签验证限制")
    Sub("多签钱包需要正确、完整的共同签名者配置。")
    Sub("未导入并确认完整多签描述符时，本应用只能执行有限验证，不能确认完整钱包归属、全部共同签名者或找零归属。此时所有输出按对外付款审核。")
    Sub("“疑似找零”只表示存在匹配线索，不代表已经验证为你的找零。请勿凭该标记跳过地址和金额核验。")
    Sub("即使完整配置已通过应用检查，也仍需由你确认共同签名者、签名门限及配置来源符合预期。多签只分散签名权限，不能消除设备被攻破、配置错误、备份丢失或共同签名者失误等风险。")
    sectionHeading(6, "7 · 内存清理与会话结束")
    Sub("不持久化存储秘密，不代表秘密从未进入手机内存，也不代表使用后所有副本都能被证明已彻底擦除。")
    Sub("本应用会清理应用可控的秘密缓冲，但无法保证系统、编译器、相机或底层组件留下的所有副本均已擦除。能够读取设备内存的攻击者仍可能获取敏感信息。")
    Sub("秘密会话中切换应用、锁屏、离开前台或失去窗口焦点，会触发会话结束与清理。重新使用时需要重新导入或授权。正在执行的平台操作可能延迟资源释放和进程退出。")
    Sub("卡片初始化成功并完成规定的清理后，应用允许在同一进程中返回卡片操作页。此时仍不能保证所有系统或底层副本均已擦除；后续签名需要重新输入 PIN 并授权。")
    sectionHeading(7, "8 · 使用风险与责任")
    Sub("本应用无法消除软件缺陷、设备故障、系统被攻破、恶意交易、备份泄露或丢失、配置错误及操作失误等风险，也不能保证避免资产损失。")
    Sub("本应用不提供资金托管、赔付或恢复保证，开发者与贡献者无法替你找回丢失的恢复资料，也无法撤销已经确认的链上交易。")
    Sub("使用本软件的风险请自行承担。对于因使用本软件造成的资金损失或其他损害，开发者与贡献者不承担责任。若无法接受，请勿使用。")
}

@Composable private fun StrictFeeSwitch(strict: Boolean, enabled: Boolean, onToggle: (Boolean) -> Unit) {
    Row(Modifier.clip(RoundedCornerShape(18.dp)).background(Soft).padding(2.dp),
        verticalAlignment = Alignment.CenterVertically) {
        NetworkSegment("关闭", !strict, Mid, enabled) { onToggle(false) }
        NetworkSegment("开启", strict, AirmailBlue, enabled) { onToggle(true) }
    }
}
