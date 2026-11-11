package org.oms.signer.session

import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardModelInfo

/**
 * Card-family copy for the generic card pages. Every function branches on [CardModel], so a new card
 * type adds a branch here instead of editing the pages, and one family's risk notice never leaks into
 * another's. Rust emits no UI text; it only supplies the facts that gate a sentence, such as
 * [CardModelInfo.pinBeforeIdentity] (04 第 3.5 节).
 */

internal fun cardFirstTapDetails(model: CardModel, info: CardModelInfo): List<String> = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> listOfNotNull(
        if (info.pinBeforeIdentity) {
            "本会话首次贴卡时，Applet 必须先校验 PIN 才能读取卡片身份（Authentikey），所以 PIN 会在尚未确认对端身份的通道中发送。"
        } else {
            null
        },
        if (info.pinBeforeIdentity) {
            "附近如有中继设备冒充卡片，可能读到这次 PIN，并在贴卡期间让真卡签署交易。请只在可信环境中贴卡。"
        } else {
            null
        },
        "PIN 通过后，Rust 用卡片身份补验本次握手并锁定这张卡，同一贴卡继续读取钱包主密钥指纹。之后本会话只接受同一张卡，换卡需要结束会话。",
    ) + cardTrustDisclosure(model)
}

internal fun cardFirstTapSummary(model: CardModel, info: CardModelInfo): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 ->
        if (info.pinBeforeIdentity) "首次输入 PIN 前，卡片身份尚未验证，存在 PIN 被截获的风险。请在可信环境中操作。"
        else "首次贴卡会先核对卡片身份，通过后再发送 PIN。"
}

internal fun cardLockedTapDetails(model: CardModel, accountChange: Boolean, cardMode: Boolean): List<String> = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> listOfNotNull(
        "将用本会话首次贴卡时锁定的卡片身份验证新握手。身份不一致时，Rust 会在发送 PIN 前拒绝并关闭通道。",
        "本会话已锁定卡片身份，仅用于内部核验，不替代 BIP32 主密钥指纹。",
        if (accountChange) "旧交易已清除；授权成功且账户读取通过后才会切换钱包。"
        else if (cardMode) "core 会再次核对当前钱包账户与已确认的签名计划。每次签名尝试后通道都会关闭；中断后必须再次贴卡并明确选择续签。" else null,
    )
}

internal fun cardLockedTapSummary(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> "新的贴卡会先核对本会话锁定的卡片身份"
}

internal fun cardTrustDisclosure(model: CardModel): List<String> = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> listOf(
        "已初始化的 Satochip 在卡内保管私钥，手机负责解析并审核交易，再请求卡片签名。",
        "卡片响应没有 MAC；不能据此声称双向认证或响应完整性保护。每个会话第一次贴卡时卡片身份未经认证，之后本会话只接受同一张卡。",
    )
}

internal fun cardSessionLabel(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 -> "本次会话 · Satochip 卡片"
}

internal fun cardAppletUnavailableMessage(model: CardModel): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 ->
        "没有检测到兼容的 Satochip Applet。本次通道已关闭，尚未发送 PIN；请确认卡片型号与 Applet。"
}

/** [model] is null on pages that run before a card type is chosen, so no family is named there. */
internal fun cardModeUnavailableMessage(model: CardModel?): String = when (model) {
    CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16 ->
        "此手机没有 NFC 硬件；Satochip 卡片模式不可用，种子模式仍可使用。"
    null -> "此手机没有 NFC 硬件；卡片模式不可用，种子模式仍可使用。"
}
