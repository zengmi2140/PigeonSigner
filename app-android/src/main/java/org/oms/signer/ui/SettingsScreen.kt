package org.oms.signer.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.oms.signer.bindings.AppNetwork

internal enum class SettingsPage(val title: String) {
    ROOT("设置"), USAGE("使用须知"), SAFETY("安全说明"), ABOUT("关于信鸽"), LICENSES("开源许可");
    fun parent(): SettingsPage? = when (this) {
        ROOT -> null
        LICENSES -> ABOUT
        else -> ROOT
    }
}

/** Local preferences and help, without network access. */
@Composable internal fun SettingsScreen(page: SettingsPage, version: String, network: AppNetwork, enabled: Boolean, onNetwork: (AppNetwork) -> Unit, open: (SettingsPage) -> Unit) {
    Page(spacing = 10.dp) {
        when (page) {
            SettingsPage.ROOT -> {
                Label("使用与安全")
                SubtleCard {
                    ListRow(IconKind.LIST, "使用须知", "离线准备、签名方式与备份", onClick = { open(SettingsPage.USAGE) })
                    ListRow(IconKind.WARNING, "安全说明", "了解设备与钱包的安全边界", onClick = { open(SettingsPage.SAFETY) })
                }
                Spacer(Modifier.height(8.dp))
                Label("偏好设置")
                SubtleCard {
                    KeyValue("语言", "简体中文", mono = false)
                    Tiny("目前仅支持简体中文。")
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Label("网络")
                        NetworkSwitch(network, enabled, onNetwork)
                    }
                }
                Spacer(Modifier.height(8.dp))
                Label("关于")
                ListRow(IconKind.MAIL, "关于信鸽", "版本、产品说明与开源许可", onClick = { open(SettingsPage.ABOUT) })
            }
            SettingsPage.USAGE -> {
                Label("准备专用离线手机")
                Sub("使用来源可信、相机正常的专用手机。拔除 SIM 卡，开启飞行模式，关闭 Wi-Fi 与蓝牙；卡片钱包还需要 NFC。")
                Label("选择签名方式")
                Sub("卡片钱包通过贴卡派生与签名，日常使用时私钥不离开卡片。临时助记词在本次会话中使用手机内存中的种子。")
                Label("用二维码交换信息")
                Sub("先将账户导入桌面观察钱包，再扫描待签名交易。核对全部付款、地址与手续费后签名，将结果二维码传回电脑。")
                Label("会话与备份")
                Sub("秘密输入后离开应用、失去窗口焦点或锁屏会结束会话，清理后退出。重新使用时需要再次导入助记词或贴卡。")
                Sub("助记词、密码短语与完整多签配置应另行可靠备份，和手机分开保管。手机不保存这些内容，不能替你找回密码短语。")
            }
            SettingsPage.SAFETY -> {
                Label("当前使用范围")
                Sub("当前版本仅供无真实资金内部测试。独立安全审计完成前，请勿用于真实资产。")
                Label("离线不等于设备可信")
                Sub("应用检查飞行模式、Wi-Fi 与蓝牙设置，不能证明射频硬件已经关闭，也无法保护被攻破的手机操作系统。")
                Label("秘密与清理")
                Sub("手机不保存钱包或秘密。会话结束会清理自有秘密缓冲并退出进程，但不能保证系统、编译器或上游库留下的所有副本都已擦除。")
                Label("密码短语与恢复")
                Sub("输入错误的密码短语也可能进入有效钱包。请核对输入和主密钥指纹，另行备份密码短语；遗忘后无法恢复对应钱包。")
                Label("卡片首次信任")
                Sub("首次发送 PIN 前，应用不能确认对端是原来的真卡。近距离主动中间人可能截获 PIN；通道响应也没有完整性认证。操作前的风险提示仍须阅读。")
                Label("多签有限验证")
                Sub("尚未导入完整多签描述符时，不能完整确认共同签名者与找零归属。请按页面提示确认配置与每笔付款，不把有限验证当作完整验证。")
            }
            SettingsPage.ABOUT -> {
                Title("Pigeon Signer · 信鸽")
                Sub("在电脑与离线签名设备之间，用二维码传递账户与交易。")
                SubtleCard { KeyValue("版本", version, mono = false); KeyValue("许可", "MIT / Apache-2.0", mono = false) }
                ListRow(IconKind.LIST, "开源许可", "查看随应用提供的许可与声明", onClick = { open(SettingsPage.LICENSES) })
                Tiny("Satochip 与 Keycard 标志归各自品牌方所有，使用其官方图形仅为识别产品，不表示合作或背书。")
            }
            SettingsPage.LICENSES -> LicenseContents()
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
    if (read.incomplete) HintCard("部分许可声明未能读取。请使用相同源码版本的 THIRD_PARTY_NOTICES.md 核对，不要将缺失视作已提供完整声明。")
    read.sections.forEach { section -> Label(section.owners); Sub(section.text) }
}
