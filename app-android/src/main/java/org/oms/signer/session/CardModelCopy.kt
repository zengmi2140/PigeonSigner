package org.oms.signer.session

import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.KeycardIdentityStatus

internal fun keycardIdentityMessage(status: KeycardIdentityStatus): String = when (status) {
    KeycardIdentityStatus.REGISTERED -> "这张卡的完整身份公钥与本机登记记录一致，握手验证通过。"
    KeycardIdentityStatus.OFFICIAL_CANDIDATE -> "握手验证通过；证书匹配官方候选，当前版本尚未启用此证书授权。"
    KeycardIdentityStatus.TEST_CERTIFICATE -> "这张卡持有与测试证书匹配的密钥，手机没有可信登记。"
    KeycardIdentityStatus.UNKNOWN_ISSUER -> "这张卡持有与证书匹配的密钥，签发者未知，手机没有可信登记。"
    KeycardIdentityStatus.MISMATCH -> "卡片身份与所选登记记录不匹配，未发送 PIN。"
}

internal fun cardFirstTapDetails(model: CardModel): List<String> = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> listOf(
        "本会话首次贴卡时，Applet 必须先校验 PIN 才能读取卡片身份（Authentikey），所以 PIN 会在尚未确认对端身份的通道中发送。",
        "附近如有中继设备冒充卡片，可能读到这次 PIN，并在贴卡期间让真卡签署交易。请只在可信环境中贴卡。",
        "PIN 通过后，Rust 用卡片身份补验本次握手并锁定这张卡，同一贴卡继续读取钱包主密钥指纹。之后本会话只接受同一张卡，换卡需要结束会话。",
    ) + cardTrustDisclosure(model)
    CardModel.KEYCARD4 -> listOf("首贴验证卡片身份并关闭连接；第二贴重新验证同一张卡，通过后才发送 PIN。")
}

internal fun cardFirstTapSummary(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 ->
        "首次输入 PIN 前，卡片身份尚未验证，存在 PIN 被截获的风险。请在可信环境中操作。"
    CardModel.KEYCARD4 -> "身份已核对；下一次贴卡将在发送 PIN 前重新验证身份。"
}

internal fun cardLockedTapDetails(model: CardModel, accountChange: Boolean, cardMode: Boolean): List<String> = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> listOfNotNull(
        "将用本会话首次贴卡时锁定的卡片身份验证新握手。身份不一致时，Rust 会在发送 PIN 前拒绝并关闭通道。",
        "本会话已锁定卡片身份，仅用于内部核验，不替代 BIP32 主密钥指纹。",
        if (accountChange) "旧交易已清除；授权成功且账户读取通过后才会切换钱包。"
        else if (cardMode) "core 会再次核对当前钱包账户与已确认的签名计划。每次签名尝试后通道都会关闭；中断后必须再次贴卡并明确选择续签。" else null,
    )
    CardModel.KEYCARD4 -> listOf("换卡或握手失败时不发送 PIN。卡片身份与钱包指纹分别核对。")
}

internal fun cardLockedTapSummary(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> "新的贴卡会先核对本会话锁定的卡片身份"
    CardModel.KEYCARD4 -> "新的贴卡会重新验证本会话锁定的 Keycard 身份"
}

internal fun cardTrustDisclosure(model: CardModel): List<String> = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> listOf(
        "已初始化的 Satochip 在卡内保管私钥，手机负责解析并审核交易，再请求卡片签名。",
        "卡片响应没有 MAC；不能据此声称双向认证或响应完整性保护。每个会话第一次贴卡时卡片身份未经认证，之后本会话只接受同一张卡。",
    )
    CardModel.KEYCARD4 -> listOf("先验证身份，再发送 PIN；手机仍负责审核交易并独立验签。")
}

/** Protocol and Applet versions as read from the card; null for a card type without a version pair. */
internal fun cardProtocolLabel(model: CardModel): String? = when (model) {
    CardModel.SATOCHIP_V0_12 -> "Satochip 协议 0.12 / Applet 0.5"
    CardModel.SATOCHIP_V0_16 -> "Satochip 协议 0.16 / Applet 0.1"
    CardModel.KEYCARD4 -> null
}

internal fun cardSessionLabel(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12 -> "本次会话 · Satochip 协议 0.12 / Applet 0.5"
    CardModel.SATOCHIP_V0_16 -> "本次会话 · Satochip 协议 0.16 / Applet 0.1"
    CardModel.KEYCARD4 -> "本次会话 · Keycard"
}

internal fun cardAppletUnavailableMessage(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 ->
        "没有检测到兼容的 Satochip Applet。本次通道已关闭，尚未发送 PIN；请确认卡片型号与 Applet。"
    CardModel.KEYCARD4 -> "没有检测到兼容的 Keycard 4.0 Applet。本次通道已关闭，尚未发送 PIN。"
}

/** [model] is null on pages that run before a card type is chosen, so no family is named there. */
internal fun cardModeUnavailableMessage(model: CardModel?): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 ->
        "此手机没有 NFC 硬件；Satochip 卡片模式不可用，种子模式仍可使用。"
    CardModel.KEYCARD4 -> "此手机没有 NFC 硬件；Keycard 模式不可用，种子模式仍可使用。"
    null -> "此手机没有 NFC 硬件；卡片模式不可用，种子模式仍可使用。"
}
