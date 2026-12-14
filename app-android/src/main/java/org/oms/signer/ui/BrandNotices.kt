package org.oms.signer.ui

import org.oms.signer.R

// Generated from brandkit/card-wallet-logos.json; public brand notices only.
internal data class CardBrandNotice(val titleRes: Int, val bodyRes: Int)

internal val cardBrandNotices = listOf(
    CardBrandNotice(R.string.settings_brand_notice_satochip_title, R.string.settings_brand_notice_satochip_body),
    CardBrandNotice(R.string.settings_brand_notice_keycard_title, R.string.settings_brand_notice_keycard_body),
)
