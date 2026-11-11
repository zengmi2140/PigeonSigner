package org.oms.signer.session

import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.CardModelInfo
import org.oms.signer.bindings.cardModelInfo
import org.oms.signer.card.NfcAvailability

/**
 * Copy baseline. Each sentence is compared verbatim for both Satochip models, so a
 * refactor cannot quietly reword a risk notice. Changing a line here is a product decision.
 */

private val FIRST_TAP_DETAILS = listOf(
    "本会话首次贴卡时，Applet 必须先校验 PIN 才能读取卡片身份（Authentikey），所以 PIN 会在尚未确认对端身份的通道中发送。",
    "附近如有中继设备冒充卡片，可能读到这次 PIN，并在贴卡期间让真卡签署交易。请只在可信环境中贴卡。",
    "PIN 通过后，Rust 用卡片身份补验本次握手并锁定这张卡，同一贴卡继续读取钱包主密钥指纹。之后本会话只接受同一张卡，换卡需要结束会话。",
    "已初始化的 Satochip 在卡内保管私钥，手机负责解析并审核交易，再请求卡片签名。",
    "卡片响应没有 MAC；不能据此声称双向认证或响应完整性保护。每个会话第一次贴卡时卡片身份未经认证，之后本会话只接受同一张卡。",
)

private const val FIRST_TAP_SUMMARY = "首次输入 PIN 前，卡片身份尚未验证，存在 PIN 被截获的风险。请在可信环境中操作。"

private val LOCKED_TAP_DETAILS = listOf(
    "将用本会话首次贴卡时锁定的卡片身份验证新握手。身份不一致时，Rust 会在发送 PIN 前拒绝并关闭通道。",
    "本会话已锁定卡片身份，仅用于内部核验，不替代 BIP32 主密钥指纹。",
)

private const val SWITCH_ACCOUNT_DETAIL = "旧交易已清除；授权成功且账户读取通过后才会切换钱包。"

private const val SIGNING_DETAIL =
    "core 会再次核对当前钱包账户与已确认的签名计划。每次签名尝试后通道都会关闭；中断后必须再次贴卡并明确选择续签。"

private const val LOCKED_TAP_SUMMARY = "新的贴卡会先核对本会话锁定的卡片身份"

private const val SESSION_LABEL = "本次会话 · Satochip 卡片"

private const val APPLET_UNAVAILABLE =
    "没有检测到兼容的 Satochip Applet。本次通道已关闭，尚未发送 PIN；请确认卡片型号与 Applet。"

private const val NO_NFC_WITH_MODEL = "此手机没有 NFC 硬件；Satochip 卡片模式不可用，种子模式仍可使用。"

private const val NO_NFC_WITHOUT_MODEL = "此手机没有 NFC 硬件；卡片模式不可用，种子模式仍可使用。"

fun main() {
    val models = listOf(CardModel.SATOCHIP_V0_12, CardModel.SATOCHIP_V0_16)
    for (model in models) {
        val info = cardModelInfo(model)
        check(info.pinBeforeIdentity) { "$model must gate the first-PIN notice" }
        check(cardFirstTapDetails(model, info) == FIRST_TAP_DETAILS) { "$model first-tap details" }
        check(cardFirstTapSummary(model, info) == FIRST_TAP_SUMMARY) { "$model first-tap summary" }
        check(cardLockedTapDetails(model, accountChange = false, cardMode = false) == LOCKED_TAP_DETAILS) {
            "$model locked-tap details"
        }
        check(cardLockedTapDetails(model, accountChange = true, cardMode = true) == LOCKED_TAP_DETAILS + SWITCH_ACCOUNT_DETAIL) {
            "$model account-switch detail"
        }
        check(cardLockedTapDetails(model, accountChange = false, cardMode = true) == LOCKED_TAP_DETAILS + SIGNING_DETAIL) {
            "$model signing detail"
        }
        check(cardLockedTapSummary(model) == LOCKED_TAP_SUMMARY) { "$model locked-tap summary" }
        check(cardTrustDisclosure(model) == FIRST_TAP_DETAILS.subList(3, 5)) { "$model trust disclosure" }
        check(cardSessionLabel(model) == SESSION_LABEL) { "$model session label" }
        check(cardAppletUnavailableMessage(model) == APPLET_UNAVAILABLE) { "$model applet message" }
        check(cardEntryMessage(NfcAvailability.NO_HARDWARE, model) == NO_NFC_WITH_MODEL) { "$model no-NFC message" }
    }

    // Both Satochip models share one wording today; a divergence would be a deliberate product change.
    val v12 = cardModelInfo(CardModel.SATOCHIP_V0_12)
    val v16 = cardModelInfo(CardModel.SATOCHIP_V0_16)
    check(cardFirstTapDetails(CardModel.SATOCHIP_V0_12, v12) == cardFirstTapDetails(CardModel.SATOCHIP_V0_16, v16))
    check(cardTrustDisclosure(CardModel.SATOCHIP_V0_12) == cardTrustDisclosure(CardModel.SATOCHIP_V0_16))
    check(cardSessionLabel(CardModel.SATOCHIP_V0_12) == cardSessionLabel(CardModel.SATOCHIP_V0_16))
    check(cardAppletUnavailableMessage(CardModel.SATOCHIP_V0_12) == cardAppletUnavailableMessage(CardModel.SATOCHIP_V0_16))

    // pin_before_identity is the only fact that decides whether the first-PIN risk notice appears,
    // so a card that verifies identity before sending the PIN cannot inherit Satochip's wording.
    val identityFirst = CardModelInfo(
        pinMinLength = 4u,
        pinMaxLength = 16u,
        accountTypes = emptyList(),
        pinBeforeIdentity = false,
    )
    for (model in models) {
        val details = cardFirstTapDetails(model, identityFirst)
        check(details.none { it.contains("PIN 会在尚未确认对端身份的通道中发送") }) { "$model leaks the first-PIN notice" }
        check(details.none { it.contains("可能读到这次 PIN") }) { "$model leaks the relay warning" }
        check(details.takeLast(2) == FIRST_TAP_DETAILS.subList(3, 5)) { "$model identity disclosure" }
        check(details.size == 3) { "$model identity-first details" }
        check(!cardFirstTapSummary(model, identityFirst).contains("PIN 被截获")) { "$model identity-first summary" }
        check(cardFirstTapSummary(model, identityFirst).contains("先核对卡片身份")) { "$model identity-first summary" }
    }

    // Pages that run before a card type is chosen must not name a card family.
    check(cardEntryMessage(NfcAvailability.NO_HARDWARE, null) == NO_NFC_WITHOUT_MODEL)
    check(!cardEntryMessage(NfcAvailability.NO_HARDWARE, null)!!.contains("Satochip"))
    check(cardEntryMessage(NfcAvailability.DISABLED, null) == "NFC 已关闭；开启 NFC 后才能开始卡片模式，种子模式仍可使用。")
    check(cardEntryMessage(NfcAvailability.ENABLED, CardModel.SATOCHIP_V0_16) == null)

    println("PASS: card-family copy matches the baseline for both Satochip models and follows pin_before_identity")
}
