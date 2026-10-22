package org.oms.signer.session

import org.oms.signer.bindings.SeedEntry

internal fun SeedEntry.choosePassphraseClearing(bytes: ByteArray): ByteArray =
    try {
        choosePassphrase(bytes)
    } finally {
        bytes.fill(0)
    }

internal fun SeedEntry.scanFrameClearing(luma: ByteArray, width: UInt, height: UInt): Boolean =
    try {
        scanFrame(luma, width, height)
    } finally {
        luma.fill(0)
    }
