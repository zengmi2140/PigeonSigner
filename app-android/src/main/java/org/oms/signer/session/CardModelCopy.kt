package org.oms.signer.session

import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.bindings.SatochipIdentityStatus

internal fun keycardIdentityMessage(status: KeycardIdentityStatus): String = when (status) {
    KeycardIdentityStatus.REGISTERED -> "已认出我的卡片，卡片身份信息核验通过。"
    KeycardIdentityStatus.TEST_CERTIFICATE -> "检测到测试证书卡片，这台手机尚未保存过此卡。"
    KeycardIdentityStatus.UNKNOWN_ISSUER -> "卡片签发者未经本机验证，这台手机尚未保存过此卡。"
    KeycardIdentityStatus.MISMATCH -> "卡片身份信息与本机保存记录不符，未发送 PIN。"
}

internal fun satochipIdentityMessage(status: SatochipIdentityStatus): String = when (status) {
    SatochipIdentityStatus.REGISTERED -> "已认出我的卡片，这一步不需要输入 PIN。"
    SatochipIdentityStatus.UNREGISTERED_V0_16 -> "这台手机还没有保存过这张 Satochip 0.16 卡片。请确认它是你本人持有或亲手准备的钱包卡片。"
    SatochipIdentityStatus.UNREGISTERED_V0_12 -> "这台手机还没有保存过这张 Satochip 0.12 卡片。请确认它是你本人持有或亲手准备的钱包卡片。"
    SatochipIdentityStatus.MISMATCH -> "卡片身份信息与本机保存或预期记录不符，未发送 PIN。"
}

internal fun cardFirstTapDetails(model: CardModel): List<String> = when (model) {
    CardModel.SATOCHIP_V0_12 -> listOf(
        "本会话首次贴卡时，该型号卡片需要先验证 PIN 才能读取卡片身份信息，因此首次 PIN 会在尚未确认对端身份的通道中发送。",
        "请在私密、安全的环境中使用自己的卡片，防范附近假卡或中继设备套取 PIN。",
        "PIN 验证通过后，手机会锁定这张卡并读取钱包指纹；之后本次使用期间只接受这同一张卡，换卡需退出钱包重新开始。",
    ) + cardTrustDisclosure(model)
    CardModel.SATOCHIP_V0_16 -> listOf(
        "第 1 步已在不发送 PIN 的情况下核对了卡片身份信息；第 3 步贴卡时会再次确认为同一张卡，通过后才发送 PIN。",
    ) + cardTrustDisclosure(model)
    CardModel.KEYCARD4 -> listOf(
        "第 1 步已核验卡片身份信息；第 3 步贴卡时会再次确认为同一张卡，确认无误后才发送 PIN。",
        "卡片保管私钥，手机负责展示交易明细并在签名前后独立核验。",
    )
}

internal fun cardFirstTapSummary(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12 ->
        "首次输入 PIN 前卡片身份信息尚未验证，请在安全私密环境中操作。"
    CardModel.SATOCHIP_V0_16 -> "贴卡解锁时将再次确认为刚才核对过的同一张卡。"
    CardModel.KEYCARD4 -> "贴卡解锁时将再次确认为刚才核对过的同一张卡。"
}

internal fun cardLockedTapDetails(model: CardModel, accountChange: Boolean, signing: Boolean): List<String> = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> listOfNotNull(
        "每次贴卡发送 PIN 前，手机都会先核对是不是刚才锁定的同一张卡；如果换了卡会立即停止，不会发送 PIN。",
        "认出同一张实体卡，不代表已核对里面的钱包账户；进入钱包或签名前仍会核对钱包指纹与账户信息。",
        if (accountChange) "切换账户会清空上一笔未完成的交易缓存；重新贴卡确认新账户无误后才会切换。"
        else if (signing) "签名前手机会再次确认卡片里的钱包账户与刚才审核的交易一致。若贴卡中途移开，重新贴回同一张卡即可继续签完剩余部分。" else null,
    )
    CardModel.KEYCARD4 -> listOf(
        "每次贴卡发送 PIN 前，手机都会先核对是不是刚才锁定的同一张 Keycard；若换卡或核验失败，绝不发送 PIN。",
        "卡片身份信息与钱包指纹会分别核对，确保实体卡与钱包账户都一致。",
    )
}

internal fun cardLockedTapSummary(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> "贴卡时会自动核对是否为本次使用的同一张卡"
    CardModel.KEYCARD4 -> "贴卡时会自动核对是否为本次使用的同一张 Keycard"
}

internal fun cardTrustDisclosure(model: CardModel): List<String> = when (model) {
    CardModel.SATOCHIP_V0_12 -> listOf(
        "已初始化的 Satochip 在卡内保管私钥，手机负责解析并审核交易，再请求卡片签名。",
        "技术边界说明：该协议卡片响应没有 MAC（不能据此声称双向认证或响应完整性保护），且不验证出厂硬件证书。每个会话第一次贴卡时卡片身份信息未经认证，之后本会话只接受同一张卡；每次签名均由手机独立验签把关。",
    )
    CardModel.SATOCHIP_V0_16 -> listOf(
        "已初始化的 Satochip 在卡内保管私钥，手机负责解析并审核交易，再请求卡片签名。",
        "技术边界说明：该协议卡片响应没有 MAC（不能据此声称双向认证或响应完整性保护），当前也不验证出厂 CA 证书；请结合本机保存记录或钱包指纹核对卡片，每次签名均由手机独立验签把关。",
    )
    CardModel.KEYCARD4 -> listOf("先核验卡片身份信息，再发送 PIN；手机仍负责审核交易并独立验签。")
}

/** Protocol and Applet versions as read from the card; null for a card type without a version pair. */
internal fun cardProtocolLabel(model: CardModel): String? = when (model) {
    CardModel.SATOCHIP_V0_12 -> "Satochip 协议 0.12 / Applet 0.5"
    CardModel.SATOCHIP_V0_16 -> "Satochip 协议 0.16 / Applet 0.1"
    CardModel.KEYCARD4 -> null
}

internal fun cardSessionLabel(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12 -> "Satochip 0.12"
    CardModel.SATOCHIP_V0_16 -> "Satochip 0.16"
    CardModel.KEYCARD4 -> "Keycard 4.0"
}

internal fun cardAppletUnavailableMessage(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 ->
        "没有检测到兼容的 Satochip 芯片应用。连接已关闭，尚未发送 PIN；请确认卡片型号。"
    CardModel.KEYCARD4 -> "没有检测到兼容的 Keycard 4.0 芯片应用。连接已关闭，尚未发送 PIN。"
}

/** [model] is null on pages that run before a card type is chosen, so no family is named there. */
internal fun cardModeUnavailableMessage(model: CardModel?): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 ->
        "此手机没有 NFC 硬件，无法使用 Satochip 硬件签名卡。请更换支持 NFC 的专用离线手机。"
    CardModel.KEYCARD4 -> "此手机没有 NFC 硬件，无法使用 Keycard 硬件签名卡。请更换支持 NFC 的专用离线手机。"
    null -> "此手机没有 NFC 硬件，无法读取或使用硬件签名卡。请更换支持 NFC 的专用离线手机。"
}

internal enum class SessionExitKind {
    SEED_IN_MEMORY,
    CARD_SESSION,
    CARD_RESET,
}

internal data class SessionExitCopy(
    val kind: SessionExitKind,
    val topBarLabel: String,
    val sheetTitle: String,
    val sheetBody: String,
    val confirmLabel: String,
)

private val cardInitSeedStages = setOf(
    CardInitStage.COPY_GUIDE,
    CardInitStage.SHOW_WORD,
    CardInitStage.REENTER,
    CardInitStage.BACKUP_ENTRY,
    CardInitStage.BACKUP_WORDS,
    CardInitStage.PASSPHRASE_CHOICE,
    CardInitStage.PASSPHRASE,
    CardInitStage.PASSPHRASE_REPEAT,
    CardInitStage.FINGERPRINT,
    CardInitStage.WRITE,
    CardInitStage.VERIFY,
)

private val nonTempWalletExitPages = setOf(
    HostPage.CARD_FAMILY,
    HostPage.CARD_IDENTIFY,
    HostPage.CARD_VERSION,
    HostPage.CARD_ACTIONS,
    HostPage.KEYCARD_REGISTRY,
    HostPage.KEYCARD_DETAIL,
    HostPage.KEYCARD_MANAGE,
    HostPage.KEYCARD_SETUP,
    HostPage.KEYCARD_CREDENTIALS,
    HostPage.CARD_PIN_MANAGE,
    HostPage.CARD_FIRST_TAP,
    HostPage.CARD_REAUTHORIZE,
    HostPage.CARD_FINGERPRINT,
)

/** Decouples exit wording by whether a mnemonic/seed currently resides in phone memory or the session is a temporary wallet. */
internal fun sessionExitCopy(state: HostState): SessionExitCopy {
    if (state.page == HostPage.CARD_RESET) {
        return SessionExitCopy(
            kind = SessionExitKind.CARD_RESET,
            topBarLabel = "退出",
            sheetTitle = "停止重置卡片？",
            sheetBody = "将停止重置卡片并返回。已发送给卡片的指令无法撤销；如结果未知，请保留助记词备份并重新检查卡片。",
            confirmLabel = "停止并返回",
        )
    }
    val seedInMemory = state.page == HostPage.CARD_INIT && state.cardInit?.stage in cardInitSeedStages
    if (seedInMemory) {
        return SessionExitCopy(
            kind = SessionExitKind.SEED_IN_MEMORY,
            topBarLabel = "清空并退出",
            sheetTitle = "清空并退出？",
            sheetBody = "将清空内存中的助记词并退出当前流程。" + CARD_INIT_CANCEL_NOTE,
            confirmLabel = "清空并退出",
        )
    }
    val tempCardWallet = state.wallet != null && !state.savedProfile && state.page !in nonTempWalletExitPages
    if (tempCardWallet && state.page == HostPage.WALLET && !state.enrollingWallet) {
        return SessionExitCopy(
            kind = SessionExitKind.CARD_SESSION,
            topBarLabel = "清空并退出",
            sheetTitle = "清空并退出本次使用？",
            sheetBody = "将清空本次临时钱包与未完成的交易数据。",
            confirmLabel = "清空并退出",
        )
    }
    return if (tempCardWallet) {
        SessionExitCopy(
            kind = SessionExitKind.CARD_SESSION,
            topBarLabel = "清空并离开",
            sheetTitle = "清空并离开？",
            sheetBody = "将清空本次临时钱包与交易记录并离开，卡内的钱包与链上资金不受影响。",
            confirmLabel = "清空并离开",
        )
    } else {
        SessionExitCopy(
            kind = SessionExitKind.CARD_SESSION,
            topBarLabel = "退出",
            sheetTitle = "退出当前流程？",
            sheetBody = "将清除本次使用状态并返回首页，卡片内的钱包不受影响。",
            confirmLabel = "退出",
        )
    }
}
