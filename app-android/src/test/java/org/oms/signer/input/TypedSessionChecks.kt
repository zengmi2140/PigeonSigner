package org.oms.signer.input

import java.io.File
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.CardInitBackupEntry
import org.oms.signer.bindings.CardModel
import org.oms.signer.bindings.PublicWalletAccount
import org.oms.signer.bindings.WalletSession
import org.oms.signer.session.HostState

/** Verifies external seed-ui vectors through CardInitBackupEntry + PassphraseInput and checks public UI state holds no secrets. */
fun checkTypedSession() {
    checkPublicStateHoldsNoWords()

    val vectors = java.io.DataInputStream(File("../test-vectors/input/seed-ui.bin").inputStream())
    try {
        repeat(vectors.readInt()) {
            val count = vectors.readInt()
            val wordIndices = List(count) { vectors.readUnsignedShort().toUShort() }
            val points = IntArray(vectors.readInt()) { vectors.readInt() }
            val id = vectors.readUTF()
            val expectedFingerprint = vectors.readUTF()
            val expectedAddress = vectors.readUTF()

            val entry = CardInitBackupEntry()
            try {
                entry.beginWords(count.toUInt())
                for (w in wordIndices) entry.pushWord(w)
                entry.finishWords()

                val material = if (points.isEmpty()) {
                    entry.chooseEmptyPassphrase(AppNetwork.BITCOIN, 0u)
                } else {
                    fun reviewed() = SecretPassphrase().run {
                        try {
                            for (point in points) check(appendScalar(point))
                            beginReview()
                            takeReviewed()
                        } finally {
                            close()
                        }
                    }
                    val (handle, rev) = reviewed()
                    val (repeatHandle, repeatRev) = reviewed()
                    try {
                        entry.choosePassphraseInput(handle, rev, repeatHandle, repeatRev, AppNetwork.BITCOIN, 0u)
                    } finally {
                        for (used in listOf(handle, repeatHandle)) {
                            used.endInput()
                            used.destroy()
                        }
                    }
                }
                try {
                    val account = material.account()
                    val fpHex = account.masterFingerprint.joinToString("") { "%02x".format(it.toInt() and 0xff) }
                    check(fpHex == expectedFingerprint) { "external fingerprint: $id ($fpHex != $expectedFingerprint)" }
                    val publicAccount = PublicWalletAccount(
                        network = AppNetwork.BITCOIN,
                        accountType = org.oms.signer.bindings.AccountType.P2WPKH,
                        derivationPath = account.path,
                        masterFingerprint = fpHex.uppercase(),
                        accountXpub = account.accountXpub,
                        multisigDescriptor = null,
                    )
                    val authentikey = byteArrayOf(
                        0x02, 0x79, 0xbe.toByte(), 0x66, 0x7e, 0xf9.toByte(), 0xdc.toByte(), 0xbb.toByte(),
                        0xac.toByte(), 0x55, 0xa0.toByte(), 0x62, 0x95.toByte(), 0xce.toByte(), 0x87.toByte(), 0x0b,
                        0x07, 0x02, 0x9b.toByte(), 0xfc.toByte(), 0xdb.toByte(), 0x2d, 0xce.toByte(), 0x28,
                        0xd9.toByte(), 0x59, 0xf2.toByte(), 0x81.toByte(), 0x5b, 0x16, 0xf8.toByte(), 0x17, 0x98.toByte(),
                    )
                    WalletSession.openCardProfile(publicAccount, CardModel.SATOCHIP_V0_16, authentikey).use { session ->
                        check(session.address(org.oms.signer.bindings.AddressChain.RECEIVE, 0u) == expectedAddress) {
                            "external address: $id"
                        }
                    }
                } finally {
                    material.close()
                }
            } finally {
                entry.cancel()
                entry.close()
            }
        }
    } finally {
        vectors.close()
    }
    println("PASS: 7 external seed-ui fingerprint/address vectors via CardInitBackupEntry + PassphraseInput, public state holds no secrets")
}

/** Public UI state may carry counts and positions, never word indices or other secret-shaped containers. */
private fun checkPublicStateHoldsNoWords() {
    val allowed = setOf(
        "wordCount", "targetWords", "editingWord", "pendingWordTarget", "wordsRejected",
        "prefixLength", "inputRevision", "wordIndex", "totalWords", "completedWords",
        "wordRevision", "enteredWords", "pendingWordCount",
    )
    val stateClasses = listOf(
        HostState::class.java,
        org.oms.signer.session.CardInitView::class.java,
        org.oms.signer.session.AddressBookUiState::class.java,
        org.oms.signer.session.TransactionUiState::class.java,
        org.oms.signer.session.CardSessionUiState::class.java,
        org.oms.signer.session.CardRegistryUiState::class.java,
    )
    for (cls in stateClasses) {
        for (field in cls.declaredFields) {
            if (field.name.contains("word", ignoreCase = true) || field.name.contains("prefix", ignoreCase = true)) {
                check(field.name in allowed) { "unexpected word field ${cls.simpleName}.${field.name}" }
                check(field.type in setOf(Int::class.javaPrimitiveType, Int::class.javaObjectType, Boolean::class.javaPrimitiveType, Long::class.javaPrimitiveType)) {
                    "word field ${cls.simpleName}.${field.name} is not a public scalar"
                }
            }
            check(field.type !in setOf(IntArray::class.java, ShortArray::class.java, CharArray::class.java)) { "array field ${cls.simpleName}.${field.name}" }
        }
    }
}
