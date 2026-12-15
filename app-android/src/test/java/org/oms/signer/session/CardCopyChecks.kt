package org.oms.signer.session

import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.SatochipIdentityStatus
import org.oms.signer.bindings.cardModelInfo
import org.oms.signer.card.NfcAvailability

/**
 * Copy baseline for Satochip v0.16 zero-PIN probe vs v0.12 fallback.
 */

private const val SESSION_LABEL_012 = "Satochip 0.12"

private const val SESSION_LABEL_016 = "Satochip 0.16"

private const val APPLET_UNAVAILABLE =
    "没有检测到兼容的 Satochip 芯片应用。连接已关闭，尚未发送 PIN；请确认卡片型号。"

private const val NO_NFC_WITH_MODEL = "此手机没有 NFC 硬件，无法使用 Satochip 硬件签名卡。请更换支持 NFC 的专用离线手机。"

private const val NO_NFC_WITHOUT_MODEL = "此手机没有 NFC 硬件，无法读取或使用硬件签名卡。请更换支持 NFC 的专用离线手机。"

fun main() {
    org.oms.signer.i18n.installCardLanguage()
    checkCardLanguages()
    val models = listOf(CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16)
    check(hostErrorMessage(HostError.CARD_WALLET_MISMATCH, CardModel.KEYCARD4).startsWith("当前卡片返回的账户与所选钱包不一致"))
    check(hostErrorMessage(HostError.WALLET_ACCOUNT_MISMATCH, CardModel.KEYCARD4).startsWith("当前助记词或密码短语生成的账户与所选钱包不一致"))
    for (error in HostError.entries) for (model in CardModel.entries) {
        val copy = hostErrorMessage(error, model)
        check(listOf("胁迫", "隐藏钱包", "真钱包", "链码异常").none(copy::contains))
    }
    for (model in models) {
        val info = cardModelInfo(model)
        check(supportsCardFactoryReset(model)) { "$model has a reset flow" }
        check(supportsPinFirstTap(model, info) == (model == CardModel.SATOCHIP_V0_12)) {
            "$model pinBeforeIdentity expectation"
        }
        check(!supportsPinFirstTap(model, info.copy(pinBeforeIdentity = false))) {
            "Identity-first rules must not enter the PIN-first flow"
        }
        check(cardSessionLabel(model) == if (model == CardModel.SATOCHIP_V0_12) SESSION_LABEL_012 else SESSION_LABEL_016) {
            "$model session label"
        }
        check(cardAppletUnavailableMessage(model) == APPLET_UNAVAILABLE) { "$model applet message" }
        check(cardEntryMessage(NfcAvailability.NO_HARDWARE, model) == NO_NFC_WITH_MODEL) { "$model no-NFC message" }
    }

    check(SatochipIdentityStatus.entries.map(::satochipIdentityMessage).distinct().size == SatochipIdentityStatus.entries.size)
    check(cardTrustDisclosure(CardModel.SATOCHIP_V0_12)[0] == cardTrustDisclosure(CardModel.SATOCHIP_V0_16)[0])
    check(cardSessionLabel(CardModel.SATOCHIP_V0_12) != cardSessionLabel(CardModel.SATOCHIP_V0_16))
    check(cardProtocolLabel(CardModel.SATOCHIP_V0_12) == "Satochip 协议 0.12 / Applet 0.5")
    check(cardProtocolLabel(CardModel.SATOCHIP_V0_16) == "Satochip 协议 0.16 / Applet 0.1")
    check(cardProtocolLabel(CardModel.KEYCARD4) == null)
    check(supportsCardFactoryReset(null)) { "an unidentified Satochip can still start the auto reset" }
    check(cardAppletUnavailableMessage(CardModel.SATOCHIP_V0_12) == cardAppletUnavailableMessage(CardModel.SATOCHIP_V0_16))

    // Pages that run before a card type is chosen must not name a card family.
    check(cardEntryMessage(NfcAvailability.NO_HARDWARE, null) == NO_NFC_WITHOUT_MODEL)
    check(!cardEntryMessage(NfcAvailability.NO_HARDWARE, null)!!.contains("Satochip"))
    check(cardEntryMessage(NfcAvailability.DISABLED, null) == "手机 NFC 已关闭；请先在系统设置中开启 NFC 再使用卡片钱包。")
    check(cardEntryMessage(NfcAvailability.ENABLED, CardModel.SATOCHIP_V0_16) == null)

    // Exit wording is decoupled by whether a mnemonic/seed is held in memory (card init) or temporary wallet is active.
    val dummyWallet = org.oms.signer.bindings.WalletSnapshot(
        org.oms.signer.bindings.AccountType.P2WPKH,
        listOf(org.oms.signer.bindings.AccountType.P2WPKH),
        byteArrayOf(1, 2, 3, 4),
        org.oms.signer.bindings.AppNetwork.BITCOIN,
        0u,
        "m/84h/0h/0h",
        "wpkh(...)",
    )
    val cardWalletExit = sessionExitCopy(HostState(page = HostPage.WALLET, wallet = dummyWallet, savedProfile = false))
    check(cardWalletExit.kind == SessionExitKind.CARD_SESSION &&
        cardWalletExit.sheetTitle == "清空并退出本次使用？" &&
        cardWalletExit.sheetBody == "将清空本次临时钱包与未完成的交易数据。" &&
        cardWalletExit.confirmLabel == "清空并退出")
    val savedWalletExit = sessionExitCopy(HostState(page = HostPage.WALLET, wallet = dummyWallet, savedProfile = true))
    check(savedWalletExit.kind == SessionExitKind.CARD_SESSION && savedWalletExit.confirmLabel == "退出")
    val reauthExit = sessionExitCopy(HostState(page = HostPage.CARD_REAUTHORIZE, wallet = dummyWallet, savedProfile = false))
    check(reauthExit.kind == SessionExitKind.CARD_SESSION && reauthExit.confirmLabel == "退出")
    val cardToolsExit = sessionExitCopy(HostState(page = HostPage.CARD_ACTIONS))
    check(cardToolsExit.kind == SessionExitKind.CARD_SESSION && cardToolsExit.confirmLabel == "退出")
    val cardInitSetupExit = sessionExitCopy(HostState(page = HostPage.CARD_INIT, cardInit = CardInitView(stage = CardInitStage.PIN)))
    check(cardInitSetupExit.kind == SessionExitKind.CARD_SESSION && cardInitSetupExit.confirmLabel == "退出")
    val cardInitSeedExit = sessionExitCopy(HostState(page = HostPage.CARD_INIT, cardInit = CardInitView(stage = CardInitStage.BACKUP_WORDS)))
    check(cardInitSeedExit.kind == SessionExitKind.SEED_IN_MEMORY && cardInitSeedExit.confirmLabel == "清空并退出")
    val cardResetExit = sessionExitCopy(HostState(page = HostPage.CARD_RESET))
    check(cardResetExit.kind == SessionExitKind.CARD_RESET && cardResetExit.sheetTitle == "停止重置卡片？")

    // Standardized terminology: my cards, card identity info & wallet fingerprint + forbidden legacy term guardrails.
    check(keycardIdentityMessage(org.oms.signer.bindings.KeycardIdentityStatus.REGISTERED).contains("我的卡片"))
    check(satochipIdentityMessage(SatochipIdentityStatus.REGISTERED).contains("我的卡片"))
    check(keycardIdentityMessage(org.oms.signer.bindings.KeycardIdentityStatus.REGISTERED).contains("卡片身份信息"))
    check(satochipIdentityMessage(SatochipIdentityStatus.MISMATCH).contains("卡片身份信息"))
    check(cardInitNoticeMessage(CardInitNotice(CardInitProblem.INVALID_CHECKSUM)).contains("点按单词即可修改"))

    val forbiddenTerms = listOf(
        "PIN 码", "常用钱包", "结束会话", "您", "Authentikey", "识别指纹", "返回卡片操作", "签名介质",
        "临时种子", "SeedQR", "CompactSeedQR", "输入助记词临时使用", "临时使用，助记词或贴卡",
        "卡片工具 → 修改 PIN / PUK 解锁",
    )
    val copySamples = buildList {
        for (error in HostError.entries) {
            add(hostErrorTitle(error))
            cardErrorAction(error)?.let { add(it.label) }
            for (model in CardModel.entries) {
                add(hostErrorMessage(error, model))
            }
        }
        for (model in CardModel.entries) {
            addAll(cardTrustDisclosure(model))
            add(cardAppletUnavailableMessage(model))
            add(cardModeUnavailableMessage(model))
        }
        for (status in org.oms.signer.bindings.KeycardIdentityStatus.entries) add(keycardIdentityMessage(status))
        for (status in SatochipIdentityStatus.entries) add(satochipIdentityMessage(status))
        for (status in org.oms.signer.card.NfcReaderStatus.entries) add(cardNfcMessage(status))
        for (avail in NfcAvailability.entries) cardEntryMessage(avail, null)?.let { add(it) }
        for (exit in listOf(cardWalletExit, cardToolsExit, cardInitSetupExit, cardInitSeedExit, cardResetExit)) {
            add(exit.sheetTitle)
            add(exit.sheetBody)
            add(exit.confirmLabel)
        }
        add(cardSigningPrompt(resume = false, sessionPin = false))
        add(cardSigningPrompt(resume = true, sessionPin = false))
        add(cardSigningPrompt(resume = false, sessionPin = true))
    }
    for (sample in copySamples) {
        for (term in forbiddenTerms) {
            check(!sample.contains(term)) { "Forbidden legacy term '$term' found in: $sample" }
        }
    }

    val keycardBlocked = hostErrorMessage(HostError.CARD_PIN_BLOCKED, CardModel.KEYCARD4)
    check(keycardBlocked.contains("「卡片工具 → 我的卡片」") && keycardBlocked.contains("未保存")) {
        "locked Keycard error copy must follow option B"
    }

    // Shared 8-section safety copy (startup notice details + settings safety page) stays aligned with
    // docs/02 and the redesigned wording; both pages read the same list.
    val safetySource = java.io.File("src/main/java/org/oms/signer/ui/SettingsScreen.kt").readText()
    check(safetySource.contains("internal val safetyTopics")) { "safety topics must have one shared source" }
    val safetyCopy = java.io.File("src/main/res/values-b+zh+Hans/strings_help.xml").readText()
    val englishCopy = java.io.File("src/main/res/values/strings_help.xml").readText()
    for (index in 1..8) {
        val key = "help_safety_topic${index}_title"
        check("R.string.$key" in safetySource && key in safetyCopy && key in englishCopy)
    }
    check("A locked card not saved on this phone cannot be unlocked from that entry." in englishCopy)
    check("Satochip does not support PUK unlock." in englishCopy)
    check("exits the current secret-bearing session process and shows a completion screen, then returns home" in englishCopy)
    check(safetyCopy.contains("8 · 使用风险与责任")) { "safety copy must keep all eight sections" }
    check(safetyCopy.contains("「卡片工具 → 我的卡片」进入对应卡片详情重设 PIN（未保存在本机的已锁定卡片不支持直接从此入口解锁）")) {
        "locked Keycard guidance must follow option B"
    }
    check(safetyCopy.contains("应用会退出当前秘密会话进程并显示完成页，之后返回首页")) {
        "card-init cleanup wording must match docs/02"
    }
    for (term in listOf("您", "恢复出厂", "联网钱包")) {
        check(!safetySource.contains(term) && !safetyCopy.contains(term)) { "Forbidden legacy term '$term' found in the safety copy" }
    }

    // U6: retired assets & legacy UI/compat symbols must remain removed, while official brand assets stay intact.
    check(!java.io.File("src/main/res/drawable-nodpi/pigeon_messenger.webp").exists()) {
        "Retired pigeon_messenger.webp must stay deleted"
    }
    for (asset in listOf(
        "src/main/res/drawable/ic_launcher.xml",
        "src/main/res/drawable/brand_pigeon.xml",
        "src/main/res/drawable-nodpi/brand_satochip.png",
        "src/main/res/drawable-nodpi/brand_keycard.png",
    )) {
        check(java.io.File(asset).isFile) { "Required brand asset missing: $asset" }
    }
    val retiredUiTokens = listOf(
        "AirmailFrame", "airmailStripes", "paperSurface", "AirmailRed", "AirmailBlue",
        "PaperColor", "PaperWhite", "PaperTextField", "pigeon_messenger", "退出本次使用",
    )
    java.io.File("src/main/java/org/oms/signer/ui").walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
        val content = file.readText()
        for (token in retiredUiTokens) {
            check(!content.contains(token)) { "Retired UI token '$token' found in ${file.path}" }
        }
    }

    println("PASS: card-family copy, exit-wording decoupling and global terminology checks")
}

private fun checkCardLanguages() {
    for (english in listOf(true, false)) {
        org.oms.signer.i18n.installCardLanguage(english)
        val mismatch = satochipIdentityMessage(SatochipIdentityStatus.MISMATCH)
        check((if (english) "No PIN was sent" else "未发送 PIN") in mismatch)
        for ((status, version) in listOf(
            SatochipIdentityStatus.UNREGISTERED_V0_12 to "0.12",
            SatochipIdentityStatus.UNREGISTERED_V0_16 to "0.16",
        )) {
            val first = satochipIdentityMessage(status)
            check("Satochip $version" in first)
            check((if (english) "prepared it yourself" else "亲手准备") in first)
        }
        for (status in org.oms.signer.bindings.KeycardIdentityStatus.entries) {
            val text = keycardIdentityMessage(status)
            check(text.isNotBlank() && text.any { it in '一'..'龥' } != english)
        }
        for (count in 1..15) {
            val expected = when {
                !english -> "还剩 $count 次"
                count == 1 -> "1 attempt remaining"
                else -> "$count attempts remaining"
            }
            check(expected in cardPinWarning(count))
        }
        check(cardPinWarning(-1).none { it.isDigit() })
        val reset = sessionExitCopy(HostState(page = HostPage.CARD_RESET))
        check((if (english) "cannot be undone" else "无法撤销") in reset.sheetBody)
        check((if (english) "keep your recovery phrase backup" else "保留助记词备份") in reset.sheetBody)
    }
}
