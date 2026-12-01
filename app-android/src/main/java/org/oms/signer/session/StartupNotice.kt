package org.oms.signer.session

/** Increase only for material safety changes, independently of the APK version.
 *  The UI redesign rewrote the notice layout and corrected two safety sentences to match docs/02;
 *  no capability or usage condition changed, so the confirmed revision stays. */
internal const val STARTUP_NOTICE_REVISION = 3
internal const val STARTUP_NOTICE_PREFERENCE = "startup_notice_revision"

internal fun startupNoticeConfirmed(savedRevision: Int, currentRevision: Int = STARTUP_NOTICE_REVISION): Boolean =
    savedRevision >= currentRevision
