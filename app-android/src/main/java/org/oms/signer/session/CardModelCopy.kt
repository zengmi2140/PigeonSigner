package org.oms.signer.session

import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIdentityStatus
import org.oms.signer.bindings.SatochipIdentityStatus

internal fun keycardIdentityMessage(status: KeycardIdentityStatus): String = when (status) {
    KeycardIdentityStatus.REGISTERED -> "已确认是已登记卡片，卡片识别码核验通过。"
    KeycardIdentityStatus.TEST_CERTIFICATE -> "检测到测试证书卡片，这台手机尚未保存过此卡。"
    KeycardIdentityStatus.UNKNOWN_ISSUER -> "卡片签发者未经本机验证，这台手机尚未保存过此卡。"
    KeycardIdentityStatus.MISMATCH -> "卡片识别码与本机保存记录不符，未发送 PIN 码。"
}

internal fun satochipIdentityMessage(status: SatochipIdentityStatus): String = when (status) {
    SatochipIdentityStatus.REGISTERED -> "已确认是已登记卡片，零 PIN 验证通过。"
    SatochipIdentityStatus.UNREGISTERED_V0_16 -> "这台手机还没有保存过这张 Satochip 0.16 卡片。请确认它是你本人持有或亲手准备的钱包卡片。"
    SatochipIdentityStatus.UNREGISTERED_V0_12 -> "这台手机还没有保存过这张 Satochip 0.12 卡片。请确认它是你本人持有或亲手准备的钱包卡片。"
    SatochipIdentityStatus.MISMATCH -> "卡片识别码与本机保存或预期记录不符，未发送 PIN 码。"
}

internal fun satochipProbeTapDetails(): List<String> = listOf(
    "第 1 步只识别卡片型号并核对卡片识别码，绝不发送 PIN 码。",
    "确认卡片后，再选择账户并在第 3 步输入 PIN 码解锁钱包。",
)

internal fun cardFirstTapDetails(model: CardModel): List<String> = when (model) {
    CardModel.SATOCHIP_V0_12 -> listOf(
        "本会话首次贴卡时，该型号卡片需要先验证 PIN 码才能读取卡片识别码，因此首次 PIN 码会在尚未确认对端身份的通道中发送。",
        "请在私密、安全的环境中使用自己的卡片，防范附近假卡或中继设备套取 PIN 码。",
        "PIN 码验证通过后，手机会锁定这张卡并读取钱包指纹；之后本次使用期间只接受这同一张卡，换卡需退出钱包重新开始。",
    ) + cardTrustDisclosure(model)
    CardModel.SATOCHIP_V0_16 -> listOf(
        "第 1 步已在不发送 PIN 码的情况下核对了卡片识别码；第 3 步贴卡时会再次确认为同一张卡，通过后才发送 PIN 码。",
    ) + cardTrustDisclosure(model)
    CardModel.KEYCARD4 -> listOf(
        "第 1 步已核验卡片识别码；第 3 步贴卡时会再次确认为同一张卡，确认无误后才发送 PIN 码。",
        "卡片保管私钥，手机负责展示交易明细并在签名前后独立核验。",
    )
}

internal fun cardFirstTapSummary(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12 ->
        "首次输入 PIN 前卡片识别码尚未验证，请在安全私密环境中操作。"
    CardModel.SATOCHIP_V0_16 -> "贴卡解锁时将再次确认为刚才核对过的同一张卡。"
    CardModel.KEYCARD4 -> "贴卡解锁时将再次确认为刚才核对过的同一张卡。"
}

internal fun cardLockedTapDetails(model: CardModel, accountChange: Boolean, cardMode: Boolean): List<String> = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> listOfNotNull(
        "每次贴卡发送 PIN 码前，手机都会先核对是不是刚才锁定的同一张卡；如果换了卡会立即停止，不会发送 PIN 码。",
        "认出同一张实体卡，不代表已核对里面的钱包账户；进入钱包或签名前仍会核对钱包指纹与账户信息。",
        if (accountChange) "切换账户会清空上一笔未完成的交易缓存；重新贴卡确认新账户无误后才会切换。"
        else if (cardMode) "签名前手机会再次确认卡片里的钱包账户与刚才审核的交易一致。若贴卡中途移开，重新贴回同一张卡即可继续签完剩余部分。" else null,
    )
    CardModel.KEYCARD4 -> listOf(
        "每次贴卡发送 PIN 码前，手机都会先核对是不是刚才锁定的同一张 Keycard；若换卡或核验失败，绝不发送 PIN 码。",
        "卡片识别码与钱包指纹会分别核对，确保实体卡与钱包账户都一致。",
    )
}

internal fun cardLockedTapSummary(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> "贴卡时会自动核对是否为本次使用的同一张卡"
    CardModel.KEYCARD4 -> "贴卡时会自动核对是否为本次使用的同一张 Keycard"
}

internal fun cardTrustDisclosure(model: CardModel): List<String> = when (model) {
    CardModel.SATOCHIP_V0_12 -> listOf(
        "已初始化的 Satochip 在卡内保管私钥，手机负责解析并审核交易，再请求卡片签名。",
        "技术边界说明：该协议卡片响应没有 MAC（不能据此声称双向认证或响应完整性保护），且不验证出厂硬件证书。每个会话第一次贴卡时卡片识别信息未经认证，之后本会话只接受同一张卡；每次签名均由手机独立验签把关。",
    )
    CardModel.SATOCHIP_V0_16 -> listOf(
        "已初始化的 Satochip 在卡内保管私钥，手机负责解析并审核交易，再请求卡片签名。",
        "技术边界说明：该协议卡片响应没有 MAC（不能据此声称双向认证或响应完整性保护），当前也不验证出厂 CA 证书；请结合本机保存记录或钱包指纹核对卡片，每次签名均由手机独立验签把关。",
    )
    CardModel.KEYCARD4 -> listOf("先核验卡片识别码，再发送 PIN 码；手机仍负责审核交易并独立验签。")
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
        "没有检测到兼容的 Satochip 芯片应用。连接已关闭，尚未发送 PIN 码；请确认卡片型号。"
    CardModel.KEYCARD4 -> "没有检测到兼容的 Keycard 4.0 芯片应用。连接已关闭，尚未发送 PIN 码。"
}

/** [model] is null on pages that run before a card type is chosen, so no family is named there. */
internal fun cardModeUnavailableMessage(model: CardModel?): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 ->
        "此手机没有 NFC 硬件；Satochip 卡片钱包不可用，仍可使用助记词临时签名。"
    CardModel.KEYCARD4 -> "此手机没有 NFC 硬件；Keycard 卡片钱包不可用，仍可使用助记词临时签名。"
    null -> "此手机没有 NFC 硬件；硬件卡片钱包不可用，仍可使用助记词临时签名。"
}

internal enum class SessionExitKind {
    SEED_IN_MEMORY,
    CARD_SESSION,
    PUBLIC_PROFILE,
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
    CardInitStage.BACKUP_SCAN,
    CardInitStage.PASSPHRASE_CHOICE,
    CardInitStage.PASSPHRASE,
    CardInitStage.PASSPHRASE_REPEAT,
    CardInitStage.FINGERPRINT,
    CardInitStage.WRITE,
    CardInitStage.VERIFY,
)

private val nonSeedCardToolPages = setOf(
    HostPage.CARD_IDENTIFY,
    HostPage.CARD_VERSION,
    HostPage.CARD_ACTIONS,
    HostPage.KEYCARD_REGISTRY,
    HostPage.KEYCARD_DETAIL,
    HostPage.KEYCARD_BACKUP,
    HostPage.KEYCARD_RECOVERY,
    HostPage.KEYCARD_SCAN,
    HostPage.KEYCARD_MANAGE,
    HostPage.KEYCARD_SETUP,
    HostPage.KEYCARD_CREDENTIALS,
    HostPage.CARD_FIRST_TAP,
    HostPage.CARD_REAUTHORIZE,
    HostPage.CARD_FINGERPRINT,
)

private val seedOnDemandSecretPages = setOf(
    HostPage.IMPORT,
    HostPage.SEED_SCAN,
    HostPage.WORDS,
    HostPage.PASSPHRASE_CHOICE,
    HostPage.PASSPHRASE,
    HostPage.PROFILE_VERIFY,
    HostPage.SIGNING,
)

/** Decouples exit wording by whether a mnemonic/seed currently resides in phone memory. */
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
    val seedInMemory = when (state.page) {
        HostPage.CARD_INIT -> state.cardInit?.stage in cardInitSeedStages
        in nonSeedCardToolPages -> false
        else -> if (state.savedProfile && !state.cardMode) {
            state.seedOnDemandSigning || state.page in seedOnDemandSecretPages
        } else {
            !state.cardMode
        }
    }
    return if (seedInMemory) {
        SessionExitCopy(
            kind = SessionExitKind.SEED_IN_MEMORY,
            topBarLabel = "清空并退出",
            sheetTitle = "清空并退出？",
            sheetBody = if (state.page == HostPage.CARD_INIT)
                "将清空内存中的助记词并退出当前流程。" + CARD_INIT_CANCEL_NOTE
            else "将清空内存中的助记词与本次临时数据，并退出当前流程。",
            confirmLabel = "清空并退出",
        )
    } else if (!state.cardMode && state.savedProfile) {
        SessionExitCopy(
            kind = SessionExitKind.PUBLIC_PROFILE,
            topBarLabel = "退出钱包",
            sheetTitle = "退出钱包？",
            sheetBody = "将清除本次会话状态并返回首页，已保存的钱包档案不受影响。",
            confirmLabel = "退出钱包",
        )
    } else {
        SessionExitCopy(
            kind = SessionExitKind.CARD_SESSION,
            topBarLabel = "退出钱包",
            sheetTitle = "退出钱包？",
            sheetBody = "将清除本次会话状态并返回首页，卡片内的钱包不受影响。",
            confirmLabel = "退出钱包",
        )
    }
}
