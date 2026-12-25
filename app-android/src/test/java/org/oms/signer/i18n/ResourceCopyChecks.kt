package org.oms.signer.i18n

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.oms.signer.R

/** Read the checked-in strings on the host JVM, where android.content.res.Resources is a stub. */
private fun catalog(folder: String, constantsOnly: Boolean = false): Map<String, String> {
    val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
    val directory = File("src/main/res/$folder")
    return buildMap {
        for (source in checkNotNull(directory.listFiles()).filter { it.name.startsWith("strings") }) {
            val strings = builder.parse(source).getElementsByTagName("string")
            for (index in 0 until strings.length) {
                val node = strings.item(index)
                if (constantsOnly && node.attributes.getNamedItem("translatable")?.nodeValue != "false") continue
                put(node.attributes.getNamedItem("name").nodeValue, node.textContent)
            }
        }
    }
}

private val chinese by lazy { catalog("values", constantsOnly = true) + catalog("values-b+zh+Hans") }
private val english by lazy { catalog("values") }
private val names by lazy { R.string::class.java.fields.associate { it.getInt(null) to it.name } }

fun chineseString(id: Int): String = chinese.getValue(names.getValue(id))
fun englishString(id: Int): String = english.getValue(names.getValue(id))

fun checkPublicCopy() {
    fun expect(id: Int, zh: String, en: String) {
        check(chineseString(id) == zh && englishString(id) == en) { names.getValue(id) }
    }
    expect(R.string.help_startup_title, "用前须知", "Before you begin")
    expect(R.string.settings_page_usage, "使用指南", "User Guide")
    expect(R.string.wallet_home_empty_guide_prefix, "还没有钱包，", "No wallets yet — ")
    expect(R.string.wallet_home_signet_empty_guide_prefix, "当前测试网暂无钱包，", "No Signet wallets yet — ")
    expect(R.string.wallet_home_learn_how, "先了解怎么用", "Read the User Guide")
    expect(R.string.wallet_home_empty_supported_cards, "支持 Satochip 0.12 / 0.16 · Keycard 4.0", "Supports Satochip 0.12 / 0.16 · Keycard 4.0")
    expect(R.string.wallet_home_empty_signet_badge, "Signet 测试网", "Signet")
    expect(R.string.card_manage_empty_pending_badge, "待记录", "Not saved")
    expect(R.string.card_manage_auto_record, "初始化新卡或保存钱包时会自动记录卡片身份。", "Card identity is recorded automatically when initializing a new card or saving a wallet.")
    expect(R.string.wallet_detail_title, "钱包详情", "Wallet details")
    expect(R.string.account_address_match_title, "地址属于本钱包", "Address belongs to this wallet")
    expect(R.string.account_address_not_found_title, "未找到这个地址", "Address not found")
    expect(R.string.account_wallet_temporary_use, "仅本次临时使用", "Use temporarily")
    expect(R.string.account_wallet_save, "保存钱包", "Save wallet")
    // Temporary and saved wallets share these actions in both languages.
    for ((temporary, saved) in listOf(
        R.string.account_wallet_policy to R.string.wallet_detail_multisig_config_title,
        R.string.account_multisig_import to R.string.wallet_pending_import_config,
        R.string.account_multisig_scan_import to R.string.wallet_import_multisig_scan,
        R.string.account_wallet_save_policy to R.string.wallet_multisig_save_config,
    )) {
        expect(temporary, chineseString(saved), englishString(saved))
    }
    fun formatted(id: Int, zh: String, en: String, vararg args: Any) {
        check(chineseString(id).format(java.util.Locale.CHINA, *args) == zh) { names.getValue(id) }
        check(englishString(id).format(java.util.Locale.US, *args) == en) { names.getValue(id) }
    }
    formatted(R.string.wallet_row_manage, "管理钱包 Alpha", "Manage wallet Alpha", "Alpha")
    formatted(R.string.account_wallet_show_address_qr, "显示地址 199 二维码", "Show QR code for address 199", 199)
    formatted(R.string.account_mode_multisig_threshold, "2-of-3 多签", "2-of-3 multisig", 2, 3)
    expect(R.string.account_export_hint, "请用观察钱包扫描二维码导入账户。", "Scan this QR code with a watch-only wallet to import the account.")
    expect(R.string.account_export_mode_text, "静态文本", "Static QR")
    expect(R.string.account_export_mode_account, "UR 动态码", "Animated UR")
    expect(R.string.account_export_qr_description, "账户二维码", "Account QR code")
    expect(R.string.common_my_wallets, "我的钱包", "My wallets")
    expect(R.string.common_offline_ready, "离线设置符合要求", "Offline settings meet requirements")
    expect(R.string.common_saved, "钱包已保存。", "Wallet saved.")
    expect(R.string.common_temporary_wallet, "临时钱包", "Temporary wallet")
    expect(R.string.common_list_view, "列表视图", "List view")
    expect(R.string.common_policy_invalid, "多签配置无效，请重新扫描。", "Invalid multisig configuration. Scan again.")
    expect(R.string.review_suspected_change_unverified, "疑似找零（未验证，仍按对外付款展示）",
        "Possible change (unverified, shown as an outgoing payment)")
    formatted(R.string.review_own_receive_not_change, "这是本钱包的收款地址，不是找零，仍按付款展示。地址索引 #27",
        "This is a receive address in this wallet, not change. It is still shown as a payment. Address index #27", 27)
    expect(R.string.review_multisig_policy_verified, "多签钱包策略已验证", "Multisig policy verified")
    check("所有输出均按对外付款展示，请逐一核对" in chineseString(R.string.review_multisig_limited_notice))
    check("All outputs are shown as payments. Check each one carefully." in englishString(R.string.review_multisig_limited_notice))
    expect(R.string.signing_resume, "继续签名", "Resume signing")
    expect(R.string.signing_abandon_cancel, "继续签名", "Continue signing")
    expect(R.string.signing_abandon_confirm, "放弃交易", "Discard transaction")
    expect(R.string.review_slide_to_sign, "滑动确认交易", "Slide to confirm")
    expect(R.string.review_total_outflow_including_fee, "本次总转出（含手续费）", "Total sent (including fee)")
    expect(R.string.review_total_payments_excluding_fee, "对外付款合计（不含手续费）", "Total payments (excluding fee)")
    expect(R.string.review_fee_unverified_title, "手续费未核验 · 请勿重复签名", "Fee not verified · Do not sign again")
    formatted(R.string.review_warning_high_fee, "手续费超过对外付款总额的 25%。", "The fee exceeds 25% of the total payments.", "25")
    formatted(R.string.review_warning_high_fee_rate, "手续费率不低于 30 sat/vB。", "The fee rate is at least 30 sat/vB.", "30")
    formatted(R.string.review_warning_change_index_far, "找零地址 #137 的派生索引较大。恢复钱包时，可能需要扩大扫描范围。", "Change address #137 is far ahead in the derivation path. You may need to increase the wallet scan range when restoring it.", 137)
    check(chineseString(R.string.review_warning_fee_with_share).format("手续费超过 25%。", "占比 26%。") ==
        "手续费超过 25%。占比 26%。")
    check(englishString(R.string.review_warning_fee_with_share).format("High fee.", "Check the amount.") ==
        "High fee. Check the amount.")
    check(chinesePlurals.getValue("review_foreign_inputs_warning" to "other").format(java.util.Locale.CHINA, 2) == "有 2 个输入不属于当前钱包，本机不会为其签名。合并多方输入时，请核对整笔交易。")
    check(englishPlurals.getValue("review_foreign_inputs_warning" to "one").format(java.util.Locale.US, 1) == "1 input does not belong to this wallet. This signer will not sign it. Check the entire transaction when combining inputs from multiple parties.")
    check(englishPlurals.getValue("review_foreign_inputs_warning" to "other").format(java.util.Locale.US, 2) == "2 inputs do not belong to this wallet. This signer will not sign them. Check the entire transaction when combining inputs from multiple parties.")
    check(chinesePlurals.getValue("review_summary_input_count" to "other").format(java.util.Locale.CHINA, 1) == "1 笔")
    check(chinesePlurals.getValue("review_signatures_count" to "other").format(java.util.Locale.CHINA, 2) == "2 个有效签名")
    check(englishPlurals.getValue("review_signatures_count" to "one").format(java.util.Locale.US, 1) == "1 valid signature")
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
