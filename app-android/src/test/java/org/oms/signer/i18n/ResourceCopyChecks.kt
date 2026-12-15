package org.oms.signer.i18n

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.oms.signer.R

/** Read the checked-in strings on the host JVM, where android.content.res.Resources is a stub. */
private fun catalog(folder: String): Map<String, String> {
    val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
    val directory = File("src/main/res/$folder")
    return buildMap {
        for (source in checkNotNull(directory.listFiles()).filter { it.name.startsWith("strings") }) {
            val strings = builder.parse(source).getElementsByTagName("string")
            for (index in 0 until strings.length) {
                val node = strings.item(index)
                put(node.attributes.getNamedItem("name").nodeValue, node.textContent)
            }
        }
    }
}

private val chinese by lazy { catalog("values-b+zh+Hans") }
private val english by lazy { catalog("values") }
private val names by lazy { R.string::class.java.fields.associate { it.getInt(null) to it.name } }

fun chineseString(id: Int): String = chinese.getValue(names.getValue(id))
fun englishString(id: Int): String = english.getValue(names.getValue(id))

fun checkPublicCopy() {
    fun expect(id: Int, zh: String, en: String) {
        check(chineseString(id) == zh && englishString(id) == en) { names.getValue(id) }
    }
    expect(R.string.help_startup_title, "用前须知", "Before you begin")
    expect(R.string.settings_page_usage, "使用指南", "Usage guide")
    expect(R.string.wallet_home_empty_title, "还没有钱包", "No wallets yet")
    expect(R.string.wallet_detail_title, "钱包详情", "Wallet details")
    expect(R.string.account_address_match_title, "地址属于本钱包", "Address belongs to this wallet")
    expect(R.string.account_address_not_found_title, "未找到这个地址", "Address not found")
    expect(R.string.account_wallet_temporary_use, "仅本次临时使用", "Use temporarily")
    expect(R.string.account_wallet_save, "保存钱包", "Save wallet")
    fun formatted(id: Int, zh: String, en: String, vararg args: Any) {
        check(chineseString(id).format(java.util.Locale.CHINA, *args) == zh) { names.getValue(id) }
        check(englishString(id).format(java.util.Locale.US, *args) == en) { names.getValue(id) }
    }
    formatted(R.string.wallet_row_manage, "管理钱包 Alpha", "Manage wallet Alpha", "Alpha")
    formatted(R.string.account_wallet_show_address_qr, "显示地址 199 二维码", "Show QR code for address 199", 199)
    formatted(R.string.account_mode_multisig_threshold, "2-of-3 多签", "2-of-3 multisig", 2, 3)
    formatted(R.string.account_export_frame_progress, "UR · 动态二维码 · 第 2 / 5 帧", "UR · Frame 2 / 5", "UR", 2, 5)
    expect(R.string.account_export_qr_description, "账户二维码", "Account QR code")
    expect(R.string.common_my_wallets, "我的钱包", "My wallets")
    expect(R.string.common_offline_ready, "离线设置符合要求", "Offline settings meet requirements")
    expect(R.string.common_saved, "钱包已保存。", "Wallet saved.")
    expect(R.string.common_temporary_wallet, "临时钱包", "Temporary wallet")
    expect(R.string.common_list_view, "列表视图", "List view")
    expect(R.string.common_policy_invalid, "多签配置无效，请重新扫描。", "Invalid multisig setup. Scan again.")
}

private fun pluralCatalog(folder: String): Map<Pair<String, String>, String> = buildMap {
    val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
    for (file in checkNotNull(File("src/main/res/$folder").listFiles()).filter { it.extension == "xml" }) {
        val groups = builder.parse(file).getElementsByTagName("plurals")
        for (i in 0 until groups.length) {
            val group = groups.item(i) as org.w3c.dom.Element
            val items = group.getElementsByTagName("item")
            for (j in 0 until items.length) {
                val item = items.item(j) as org.w3c.dom.Element
                put(group.getAttribute("name") to item.getAttribute("quantity"), item.textContent)
            }
        }
    }
}

private val pluralNames by lazy { R.plurals::class.java.fields.associate { it.getInt(null) to it.name } }
private val chinesePlurals by lazy { pluralCatalog("values-b+zh+Hans") }
private val englishPlurals by lazy { pluralCatalog("values") }

fun installCardLanguage(english: Boolean = false) = CardText.bind(object : UiMessageResources {
    private fun render(template: String, args: Array<out Any>): String {
        val value = template.replace("\\n", "\n").replace("\\'", "'").removeSurrounding("\"")
        return if (args.isEmpty()) value else value.format(java.util.Locale.ROOT, *args)
    }

    override fun getString(resourceId: Int, arguments: Array<out Any>): String =
        render(if (english) englishString(resourceId) else chineseString(resourceId), arguments)

    override fun getPlural(resourceId: Int, quantity: Int, arguments: Array<out Any>): String {
        val templates = if (english) englishPlurals else chinesePlurals
        val category = if (english && quantity == 1) "one" else "other"
        return render(templates.getValue(pluralNames.getValue(resourceId) to category), arguments)
    }
})
