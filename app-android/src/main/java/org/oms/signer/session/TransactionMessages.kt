package org.oms.signer.session

import org.oms.signer.R
import org.oms.signer.i18n.CardText

// Only the rejection code is structured. Read the one-based location from the
// existing FFI display prefix for presentation only. Never echo arbitrary details.
internal fun transactionRejection(code: String, reason: String): RejectionView {
    val id = when (code) {
        "malformed" -> R.string.tx_malformed
        "unsupported_version" -> R.string.tx_unsupported_version
        "v2_field_in_v0" -> R.string.tx_v2_field_in_v0
        "too_large" -> R.string.tx_too_large
        "no_inputs" -> R.string.tx_no_inputs
        "no_outputs" -> R.string.tx_no_outputs
        "missing_utxo" -> R.string.tx_missing_utxo
        "missing_full_prevtx" -> R.string.tx_missing_full_prevtx
        "utxo_mismatch" -> R.string.tx_utxo_mismatch
        "conflicting_utxo_amounts" -> R.string.tx_conflicting_utxo_amounts
        "repeated_unverified_tx" -> R.string.tx_repeated_unverified_tx
        "amount_out_of_range" -> R.string.tx_amount_out_of_range
        "negative_fee" -> R.string.tx_negative_fee
        "unsupported_sighash" -> R.string.tx_unsupported_sighash
        "path_outside_wallet" -> R.string.tx_path_outside_wallet
        "forged_claim" -> R.string.tx_forged_claim
        "duplicate_claim" -> R.string.tx_duplicate_claim
        "unexpected_script" -> R.string.tx_unexpected_script
        "already_finalized" -> R.string.tx_already_finalized
        "nonzero_op_return" -> R.string.tx_nonzero_op_return
        "undisplayable_output" -> R.string.tx_undisplayable_output
        "policy_required" -> R.string.tx_policy_required
        "no_signable_inputs" -> R.string.tx_no_signable_inputs
        "invalid_partial_signature" -> R.string.tx_invalid_partial_signature
        "not_owned" -> R.string.tx_not_owned
        else -> R.string.tx_rejected
    }
    val match = Regex(CardText.get(R.string.tx_location_pattern)).find(reason)
    val location = if (match == null) CardText.get(R.string.tx_unlocated) else {
        val input = match.groupValues[2] == CardText.get(R.string.tx_location_input)
        CardText.get(if (input) R.string.tx_input else R.string.tx_output, match.groupValues[1])
    }
    return RejectionView(code, CardText.get(id, location))
}

private val invalidSignature = Regex("signature for item ([0-9]+) does not verify against the expected public key")
private val refusedItem = Regex("backend refused item ([0-9]+): (.+)")

// SignSnapshot has no rejection code. Keep the original item ID, never a guessed input number.
internal fun signingRejection(reason: String?): String {
    invalidSignature.matchEntire(reason.orEmpty())?.let {
        return CardText.get(R.string.tx_invalid_signature, it.groupValues[1])
    }
    refusedItem.matchEntire(reason.orEmpty())?.let {
        val detail = when (it.groupValues[2]) {
            "derived public key does not match the signing plan" -> R.string.tx_public_key_mismatch
            "signature algorithm not supported by this backend" -> R.string.tx_unsupported_algorithm
            "device rejected the request" -> R.string.tx_card_refused
            "internal backend error" -> R.string.tx_internal_backend_error
            else -> R.string.card_access_signature_rejected
        }
        return CardText.get(R.string.tx_item, it.groupValues[1], CardText.get(detail))
    }
    return CardText.get(when (reason) {
        "backend reported completion without signing every item" -> R.string.tx_missing_signatures
        "backend error: backend session has ended" -> R.string.tx_session_ended
        "backend error: backend requires authorization" -> R.string.tx_authorization_required
        "backend error: backend is not connected" -> R.string.tx_disconnected
        "backend error: backend timed out" -> R.string.tx_timeout
        "backend error: request not supported by this backend" -> R.string.tx_unsupported_request
        "backend error: invalid derivation path" -> R.string.tx_invalid_derivation_path
        "backend error: internal backend error" -> R.string.tx_internal_backend_error
        else -> R.string.card_access_signature_rejected
    })
}
