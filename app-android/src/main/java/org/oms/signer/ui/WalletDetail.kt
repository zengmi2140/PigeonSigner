package org.oms.signer.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.oms.signer.bindings.AddressChain
import org.oms.signer.bindings.AddressMatch
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.bindings.ImportedMultisigView
import org.oms.signer.bindings.PublicWallet
import org.oms.signer.R
import org.oms.signer.bindings.SessionException
import org.oms.signer.bindings.inspectMultisig
import org.oms.signer.camera.CameraScanMode
import org.oms.signer.camera.PublicScanResult
import org.oms.signer.camera.QrScanPreview
import org.oms.signer.session.SessionController
import org.oms.signer.session.WalletProfile
import org.oms.signer.session.WalletProfileKind

private enum class DetailPage {
    OVERVIEW,
    ADDRESS,
    ADDRESS_SCAN,
    ADDRESS_RESULT,
    ACCOUNT_QR,
    MULTISIG_CONFIG,
    POLICY_SCAN,
    POLICY_REVIEW,
}
private enum class PolicyScanPurpose { COMPLETE, REUSE }
private data class PublicAddressLookup(
    val address: String?,
    val match: AddressMatch?,
    val invalid: Boolean,
    val failed: Boolean = false,
    val networkHint: AppNetwork? = null,
)

@Composable
internal fun WalletDetail(
    profile: WalletProfile,
    signerLabel: String,
    visible: Boolean,
    permission: CameraPermission,
    session: SessionController,
    editBusy: Boolean,
    editError: String?,
    requestCamera: () -> Unit,
    openSettings: () -> Unit,
    onBack: () -> Unit,
    onSign: (WalletProfile) -> Unit,
    onChrome: (WorkbenchChrome) -> Unit,
    onRenameProfile: (java.util.UUID, String) -> Unit = { _, _ -> },
    onDeleteProfile: (java.util.UUID) -> Unit = {},
    onCompletePolicy: (java.util.UUID, String) -> Unit = { _, _ -> },
    onReusePolicy: (java.util.UUID, String) -> Unit = { _, _ -> },
    onClearProfileEditError: () -> Unit = {},
    openingCardBounds: Rect? = null,
    onCardOpened: () -> Unit = {},
) {
    val wallet = remember(profile.account) { runCatching { PublicWallet.restore(profile.account) }.getOrNull() }
    DisposableEffect(wallet) { onDispose { wallet?.close() } }
    var page by remember(profile.profileId) { mutableStateOf(DetailPage.OVERVIEW) }
    var chain by remember(profile.profileId) { mutableStateOf(AddressChain.RECEIVE) }
    var addressPage by remember(profile.profileId) { mutableStateOf(0) }
    var rows by remember(profile.account) { mutableStateOf<List<String>>(emptyList()) }
    var selectedAddress by remember(profile.profileId) { mutableStateOf<Int?>(null) }
    var scanError by remember(profile.profileId) { mutableStateOf<String?>(null) }
    var scanRevision by remember(profile.profileId) { mutableStateOf(0L) }
    var scanProgress by remember(profile.profileId) { mutableStateOf(0) }
    var lookup by remember(profile.profileId) { mutableStateOf<PublicAddressLookup?>(null) }
    var pendingAddress by remember(profile.profileId) { mutableStateOf<String?>(null) }
    var importedPolicy by remember(profile.profileId) { mutableStateOf<ImportedMultisigView?>(null) }
    var policyPurpose by remember(profile.profileId) { mutableStateOf(PolicyScanPurpose.COMPLETE) }
    var policyOrigin by remember(profile.profileId) { mutableStateOf(DetailPage.OVERVIEW) }
    var awaitingPolicySave by remember(profile.profileId) { mutableStateOf(false) }
    var sawPolicyBusy by remember(profile.profileId) { mutableStateOf(false) }
    var showUnconfiguredMultisigRisk by remember(profile.profileId) { mutableStateOf(false) }
    var managementProfile by remember(profile.profileId) { mutableStateOf<WalletProfile?>(null) }
    val export = remember(wallet) { runCatching { wallet?.exportAccount() }.getOrNull() }
    val policy = remember(profile.account) {
        profile.account.multisigDescriptor?.let {
            runCatching { inspectMultisig(profile.account.network, it, byteArrayOf()) }.getOrNull()
        }
    }

    fun startScan(target: DetailPage) {
        scanError = null
        scanProgress = 0
        scanRevision++
        awaitingPolicySave = false
        sawPolicyBusy = false
        onClearProfileEditError()
        if (target == DetailPage.ADDRESS_SCAN) {
            pendingAddress = null
            lookup = null
        }
        page = target
    }

    fun startPolicyScan(purpose: PolicyScanPurpose, origin: DetailPage) {
        policyPurpose = purpose
        policyOrigin = origin
        importedPolicy = null
        startScan(DetailPage.POLICY_SCAN)
    }

    val back = {
        when {
            selectedAddress != null -> selectedAddress = null
            page == DetailPage.ADDRESS_RESULT -> {
                pendingAddress = null
                lookup = null
                page = DetailPage.ADDRESS
            }
            page == DetailPage.ADDRESS_SCAN -> page = DetailPage.ADDRESS
            page == DetailPage.POLICY_REVIEW -> startScan(DetailPage.POLICY_SCAN)
            page == DetailPage.POLICY_SCAN -> {
                awaitingPolicySave = false
                sawPolicyBusy = false
                onClearProfileEditError()
                page = policyOrigin
            }
            page != DetailPage.OVERVIEW -> page = DetailPage.OVERVIEW
            else -> onBack()
        }
    }
    val currentBack by rememberUpdatedState(back)
    val detailPageTitle = when (page) {
        DetailPage.OVERVIEW -> stringResource(R.string.wallet_detail_title)
        DetailPage.ADDRESS -> stringResource(R.string.common_addresses)
        DetailPage.ADDRESS_SCAN -> stringResource(R.string.wallet_detail_scan_address_title)
        DetailPage.ADDRESS_RESULT -> stringResource(R.string.wallet_detail_address_result_title)
        DetailPage.ACCOUNT_QR -> stringResource(R.string.common_export_account)
        DetailPage.MULTISIG_CONFIG -> stringResource(R.string.wallet_detail_multisig_config_title)
        DetailPage.POLICY_SCAN -> stringResource(R.string.wallet_detail_scan_multisig_title)
        DetailPage.POLICY_REVIEW -> stringResource(R.string.wallet_detail_review_multisig_title)
    }
    val wrongTypePolicyMessage = stringResource(R.string.wallet_scan_wrong_type_policy)
    val samePolicyMessage = stringResource(R.string.wallet_scan_same_policy)
    val missingSignerMessage = stringResource(R.string.wallet_scan_missing_signer)
    val invalidPolicyMessage = stringResource(R.string.wallet_scan_invalid_policy)
    val addressNotFoundMessage = stringResource(R.string.wallet_scan_address_not_found)
    LaunchedEffect(page, detailPageTitle) {
        onChrome(WorkbenchChrome(title = detailPageTitle, showBack = true, onBack = { currentBack() }))
    }
    LaunchedEffect(profile.account.multisigDescriptor) {
        if (awaitingPolicySave && policyPurpose == PolicyScanPurpose.COMPLETE && !profile.pendingMultisig) {
            awaitingPolicySave = false
            sawPolicyBusy = false
            importedPolicy = null
            page = DetailPage.OVERVIEW
        }
    }
    LaunchedEffect(awaitingPolicySave, editBusy, editError) {
        if (!awaitingPolicySave) {
            sawPolicyBusy = false
            return@LaunchedEffect
        }
        if (editBusy) {
            sawPolicyBusy = true
            return@LaunchedEffect
        }
        if (sawPolicyBusy || editError != null) {
            awaitingPolicySave = false
            sawPolicyBusy = false
            return@LaunchedEffect
        }
        withFrameNanos { }
        if (awaitingPolicySave && !editBusy) {
            awaitingPolicySave = false
            sawPolicyBusy = false
        }
    }
    BackHandler(visible) { currentBack() }

    LaunchedEffect(wallet, chain, addressPage) {
        rows = emptyList()
        if (wallet != null) rows = withContext(Dispatchers.Default) {
            runCatching { List(10) { wallet.address(chain, (addressPage * 10 + it).toUInt()) } }.getOrDefault(emptyList())
        }
    }
    LaunchedEffect(wallet, pendingAddress) {
        val address = pendingAddress ?: return@LaunchedEffect
        lookup = null
        if (wallet != null) lookup = withContext(Dispatchers.Default) {
            val hint = runCatching { org.oms.signer.bindings.detectQrTextNetworkHint(address) }.getOrNull()
            try { PublicAddressLookup(address, wallet.findAddress(address), false, networkHint = hint) }
            catch (_: SessionException.InvalidAddress) { PublicAddressLookup(null, null, true) }
            catch (_: Exception) { PublicAddressLookup(null, null, false, failed = true) }
        }
    }

    CompositionLocalProvider(LocalPageScroll provides androidx.compose.runtime.key(page) { rememberScrollState() }) {
        var pendingAddressNotice by remember(profile.profileId, profile.pendingMultisig) { mutableStateOf(false) }
        Box(Modifier.fillMaxSize()) {
            when (page) {
                DetailPage.OVERVIEW -> Page(spacing = 24.dp, foot = {
                    Primary(
                        stringResource(R.string.common_scan_tx),
                        enabled = !editBusy && wallet != null,
                        icon = IconKind.QR,
                        tag = "wallet_detail_scan_transaction",
                    ) {
                        if (profile.pendingMultisig) showUnconfiguredMultisigRisk = true else onSign(profile)
                    }
                }) {
                    BoxWithConstraints(Modifier.fillMaxWidth().zIndex(1f)) {
                        var target by remember { mutableStateOf<Rect?>(null) }
                        val progress = remember(openingCardBounds) { Animatable(0f) }
                        LaunchedEffect(openingCardBounds, target) {
                            if (openingCardBounds != null && target != null) {
                                progress.animateTo(1f, tween(360))
                                onCardOpened()
                            }
                        }
                        WalletProfileCardFace(
                            profile,
                            signerLabel,
                            Modifier.fillMaxWidth()
                                .height(walletFaceHeight(maxWidth, LocalDensity.current.fontScale))
                                .onGloballyPositioned { coordinates ->
                                    val origin = coordinates.positionInRoot()
                                    val bounds = Rect(
                                        origin.x, origin.y,
                                        origin.x + coordinates.size.width, origin.y + coordinates.size.height,
                                    )
                                    if (target == null) target = bounds
                                }
                                .graphicsLayer {
                                    if (openingCardBounds != null) {
                                        val destination = target
                                        if (destination == null) {
                                            alpha = 0f
                                        } else {
                                            val remaining = 1f - progress.value
                                            transformOrigin = TransformOrigin(0f, 0f)
                                            translationX = (openingCardBounds.left - destination.left) * remaining
                                            translationY = (openingCardBounds.top - destination.top) * remaining
                                            scaleX = 1f + (openingCardBounds.width / destination.width - 1f) * remaining
                                            scaleY = 1f + (openingCardBounds.height / destination.height - 1f) * remaining
                                        }
                                    }
                                },
                            detailShadow = true,
                        )
                    }
                    editError?.let { HintCard(it, kind = HintKind.DANGER) }
                    if (wallet == null) HintCard(stringResource(R.string.wallet_detail_load_failed), kind = HintKind.DANGER)
                    SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                        if (profile.pendingMultisig) {
                            ListRow(
                                IconKind.QR,
                                stringResource(R.string.account_wallet_export_local_cosigner),
                                stringResource(R.string.wallet_pending_export_key_detail),
                                enabled = export != null,
                                tag = "wallet_detail_export_multisig_key",
                            ) { page = DetailPage.ACCOUNT_QR }
                            Hairline(46.dp)
                            ListRow(
                                icon = IconKind.SETTINGS,
                                title = stringResource(R.string.wallet_pending_import_config),
                                subtitle = stringResource(R.string.wallet_pending_import_config_detail),
                                trailingBadge = stringResource(R.string.wallet_pending_badge),
                                enabled = !editBusy,
                                tag = "wallet_detail_import_multisig_config",
                                onClick = { startPolicyScan(PolicyScanPurpose.COMPLETE, DetailPage.OVERVIEW) },
                            )
                            Hairline(46.dp)
                            ListRow(
                                icon = IconKind.LIST,
                                title = stringResource(R.string.account_address_receive_chain),
                                subtitle = stringResource(R.string.wallet_pending_receive_detail),
                                trailingText = stringResource(R.string.wallet_pending_receive_status),
                                dimmed = true,
                                enabled = true,
                                tag = "wallet_detail_receive_addresses_pending",
                                onClick = { pendingAddressNotice = !pendingAddressNotice },
                            )
                        } else {
                            ListRow(
                                IconKind.LIST,
                                stringResource(R.string.account_address_receive_chain),
                                stringResource(R.string.wallet_receive_addresses_detail),
                                enabled = wallet != null,
                                tag = "wallet_detail_receive_addresses",
                            ) { page = DetailPage.ADDRESS }
                            Hairline(46.dp)
                            ListRow(
                                IconKind.QR,
                                stringResource(
                                    if (profile.kind == WalletProfileKind.MultiSig) R.string.wallet_export_multisig_key
                                    else R.string.common_export_account,
                                ),
                                if (profile.kind == WalletProfileKind.MultiSig)
                                    stringResource(R.string.wallet_export_multisig_detail)
                                else stringResource(R.string.wallet_export_account_detail),
                                enabled = export != null,
                                tag = "wallet_detail_export_account",
                            ) { page = DetailPage.ACCOUNT_QR }
                            if (profile.kind == WalletProfileKind.MultiSig) {
                                Hairline(46.dp)
                                ListRow(
                                    IconKind.SETTINGS,
                                    stringResource(R.string.wallet_detail_multisig_config_title),
                                    policy?.let {
                                        stringResource(
                                            R.string.wallet_multisig_policy_detail,
                                            it.threshold,
                                            it.cosigners.size,
                                        )
                                    } ?: stringResource(R.string.wallet_multisig_policy_confirmed),
                                    tag = "wallet_detail_multisig_policy",
                                ) { page = DetailPage.MULTISIG_CONFIG }
                            }
                        }
                        Hairline(46.dp)
                        ListRow(
                            IconKind.MORE,
                            stringResource(R.string.wallet_manage),
                            stringResource(R.string.wallet_manage_detail),
                            tag = "wallet_detail_manage",
                        ) {
                            managementProfile = profile
                        }
                    }
                    if (profile.pendingMultisig && pendingAddressNotice) {
                        HintCard(
                            stringResource(R.string.wallet_pending_receive_notice),
                            kind = HintKind.WARNING,
                        ) {
                            Spacer(Modifier.height(6.dp))
                            Ghost(stringResource(R.string.wallet_import_multisig_scan), enabled = !editBusy) {
                                pendingAddressNotice = false
                                startPolicyScan(PolicyScanPurpose.COMPLETE, DetailPage.OVERVIEW)
                            }
                        }
                    }
                }
                DetailPage.ADDRESS -> Page(spacing = 6.dp, foot = {
                    Primary(
                        stringResource(R.string.account_wallet_verify_address),
                        enabled = wallet != null && !profile.pendingMultisig,
                        icon = IconKind.QR,
                        tag = "wallet_detail_verify_address",
                    ) {
                        startScan(DetailPage.ADDRESS_SCAN)
                    }
                }) {
                    AddressListContent(
                        chain = chain,
                        page = addressPage,
                        rows = rows,
                        pageSize = SessionController.ADDRESS_PAGE_SIZE,
                        pageCount = SessionController.ADDRESS_PAGES,
                        enabled = wallet != null && !profile.pendingMultisig,
                        emptyPlaceholder = stringResource(R.string.wallet_address_deriving),
                        onChainChange = { chain = it; addressPage = 0 },
                        onPageChange = { addressPage = it },
                        onShowQr = { selectedAddress = it },
                    )
                }
                DetailPage.ACCOUNT_QR -> {
                    if (export != null) {
                        AccountExportPage(
                            data = export,
                            visible = visible,
                            onDone = back,
                            onImportPolicy = if (profile.pendingMultisig) {
                                { startPolicyScan(PolicyScanPurpose.COMPLETE, DetailPage.ACCOUNT_QR) }
                            } else null,
                            onReusePolicy = if (profile.kind == WalletProfileKind.MultiSig && !profile.pendingMultisig) {
                                { startPolicyScan(PolicyScanPurpose.REUSE, DetailPage.ACCOUNT_QR) }
                            } else null,
                        )
                    } else {
                        Page(foot = { Ghost(stringResource(R.string.common_done), onClick = back) }) {
                            Tiny(stringResource(R.string.wallet_account_qr_failed), center = true)
                        }
                    }
                }
                DetailPage.MULTISIG_CONFIG -> Page {
                    if (policy == null) {
                        HintCard(stringResource(R.string.wallet_multisig_config_read_failed), kind = HintKind.DANGER)
                    } else {
                        MultisigPolicyReviewContent(
                            imported = policy,
                            network = profile.account.network,
                            showNetworkRow = false,
                            localLabel = stringResource(R.string.account_multisig_local_source, signerLabel),
                            isLocal = { cosigner ->
                                isLocalCosigner(
                                    cosigner = cosigner,
                                    localFingerprint = profile.account.masterFingerprint,
                                    localPath = profile.account.derivationPath,
                                    localXpub = profile.account.accountXpub,
                                )
                            },
                        )
                    }
                }
                DetailPage.ADDRESS_SCAN, DetailPage.POLICY_SCAN -> Page(
                    spacing = 6.dp,
                    centerBody = !permission.granted || scanError != null,
                    foot = {
                        if (!permission.granted) Primary(
                            stringResource(
                                if (permission.blocked) R.string.common_app_settings
                                else R.string.common_allow_camera,
                            ),
                            tag = if (permission.blocked) "wallet_detail_open_app_settings"
                            else "wallet_detail_camera_permission",
                            onClick = if (permission.blocked) openSettings else requestCamera,
                        ) else if (scanError != null) {
                            Primary(
                                stringResource(R.string.common_scan_again),
                                tag = "wallet_detail_scan_again",
                            ) { startScan(page) }
                        } else if (shouldShowScannerRestart(scanProgress, scanError)) {
                            Ghost(stringResource(R.string.common_scan_again)) { startScan(page) }
                        }
                    },
                ) {
                    val scanPage = page
                    ScannerViewport(
                        permissionGranted = permission.granted,
                        permissionBlocked = permission.blocked,
                        visible = visible,
                        foreground = visible,
                        scanError = scanError,
                        scanPercent = scanProgress,
                        prompt = if (scanPage == DetailPage.ADDRESS_SCAN) {
                            stringResource(R.string.common_address_hint)
                        } else {
                            stringResource(R.string.wallet_scan_policy_prompt)
                        },
                        showProgress = scanPage == DetailPage.POLICY_SCAN,
                    ) {
                        QrScanPreview(
                            Modifier.fillMaxWidth()
                                .height(minOf(244.dp, LocalViewport.current - 120.dp).coerceAtLeast(160.dp)),
                            if (scanPage == DetailPage.ADDRESS_SCAN) CameraScanMode.ADDRESS else CameraScanMode.POLICY,
                            scanRevision,
                            onPublic = { result ->
                                when (result) {
                                    is PublicScanResult.Progress -> scanProgress = result.percent
                                    is PublicScanResult.Error -> {
                                        scanProgress = 0
                                        scanError = result.message
                                    }
                                    is PublicScanResult.Address -> if (scanPage == DetailPage.ADDRESS_SCAN) {
                                        pendingAddress = result.text
                                        page = DetailPage.ADDRESS_RESULT
                                    } else {
                                        scanProgress = 0
                                        scanError = wrongTypePolicyMessage
                                    }
                                    is PublicScanResult.PolicyText, is PublicScanResult.PolicyUrOutput -> if (scanPage == DetailPage.POLICY_SCAN) {
                                        val imported = inspectScannedMultisig(profile.account.network, result)
                                        val valid = imported != null && runCatching {
                                            PublicWallet.restore(profile.account.copy(multisigDescriptor = imported.descriptor)).use { }
                                        }.isSuccess
                                        if (valid && policyPurpose == PolicyScanPurpose.REUSE &&
                                            imported.descriptor == profile.account.multisigDescriptor
                                        ) {
                                            scanProgress = 0
                                            scanError = samePolicyMessage
                                        } else if (valid) {
                                            importedPolicy = imported
                                            page = DetailPage.POLICY_REVIEW
                                        } else {
                                            scanProgress = 0
                                            val scannedHint = when (result) {
                                                is PublicScanResult.PolicyUrOutput -> runCatching {
                                                    org.oms.signer.bindings.inspectMultisigAuto("", result.cbor).network
                                                }.getOrNull()
                                                is PublicScanResult.PolicyText -> runCatching {
                                                    org.oms.signer.bindings.detectQrTextNetworkHint(result.text)
                                                }.getOrNull()
                                            }
                                            val networkError = org.oms.signer.session.crossNetworkScanMessage(
                                                profile.account.network,
                                                scannedHint,
                                            )
                                            scanError = networkError ?: if (imported != null) {
                                                missingSignerMessage
                                            } else invalidPolicyMessage
                                        }
                                    } else {
                                        scanProgress = 0
                                        scanError = addressNotFoundMessage
                                    }
                                    else -> {
                                        scanProgress = 0
                                        scanError = if (scanPage == DetailPage.POLICY_SCAN) {
                                            wrongTypePolicyMessage
                                        } else {
                                            addressNotFoundMessage
                                        }
                                    }
                                }
                            },
                            onFailure = { scanError = it },
                            onDrain = session::trackCameraDrain,
                            expectedNetwork = profile.account.network,
                        )
                    }
                }
                DetailPage.ADDRESS_RESULT -> {
                    val result = lookup
                    val status = classifyAddressResult(
                        loading = result == null && wallet != null,
                        invalid = result?.invalid == true,
                        failed = result?.failed == true || (result == null && wallet == null),
                        match = result?.match,
                    )
                    Page(
                        centerBody = status == AddressResultStatus.INVALID || status == AddressResultStatus.FAILED,
                        foot = {
                            if (status == AddressResultStatus.MATCHED) {
                                Primary(
                                    stringResource(R.string.wallet_address_list_back),
                                    tag = "wallet_detail_address_result_back",
                                    onClick = back,
                                )
                            } else {
                                Primary(
                                    stringResource(R.string.common_scan_again),
                                    tag = "wallet_detail_address_rescan",
                                    onClick = { startScan(DetailPage.ADDRESS_SCAN) },
                                )
                                Quiet(
                                    stringResource(R.string.wallet_address_list_back),
                                    tag = "wallet_detail_address_result_back",
                                    onClick = back,
                                )
                            }
                        },
                    ) {
                        AddressVerificationResultContent(
                            loading = result == null,
                            invalid = result?.invalid == true,
                            failed = result?.failed == true,
                            address = result?.address,
                            match = result?.match,
                            expectedNetwork = profile.account.network,
                            detectedNetworkHint = result?.networkHint,
                            accountPath = profile.account.derivationPath,
                        )
                    }
                }
                DetailPage.POLICY_REVIEW -> importedPolicy?.let { imported ->
                    val scroll = LocalPageScroll.current
                    val atEnd by remember(scroll) {
                        derivedStateOf { scroll.maxValue != Int.MAX_VALUE && scroll.value >= scroll.maxValue - 10 }
                    }
                    Page(foot = {
                        if (!atEnd) Tiny(stringResource(R.string.wallet_multisig_review_scroll), center = true)
                        Primary(
                            stringResource(
                                if (policyPurpose == PolicyScanPurpose.COMPLETE) R.string.wallet_multisig_save_config
                                else R.string.wallet_multisig_save_new_wallet,
                            ),
                            enabled = !editBusy && !awaitingPolicySave && atEnd,
                            tag = "wallet_detail_multisig_save",
                        ) {
                            awaitingPolicySave = true
                            sawPolicyBusy = false
                            onClearProfileEditError()
                            if (policyPurpose == PolicyScanPurpose.COMPLETE) {
                                onCompletePolicy(profile.profileId, imported.descriptor)
                            } else {
                                onReusePolicy(profile.profileId, imported.descriptor)
                            }
                        }
                        Quiet(
                            stringResource(
                                if (policyPurpose == PolicyScanPurpose.COMPLETE) R.string.account_wallet_scanner_return
                                else R.string.common_cancel,
                            ),
                            enabled = !editBusy && !awaitingPolicySave,
                            tag = "wallet_detail_multisig_cancel",
                        ) {
                            awaitingPolicySave = false
                            sawPolicyBusy = false
                            importedPolicy = null
                            onClearProfileEditError()
                            page = if (policyPurpose == PolicyScanPurpose.COMPLETE) DetailPage.OVERVIEW else policyOrigin
                        }
                    }) {
                        if (policyPurpose == PolicyScanPurpose.REUSE) {
                            val fp = profile.account.masterFingerprint.uppercase(Locale.ROOT).chunked(4).joinToString(" ")
                            HintCard(
                                stringResource(
                                    R.string.wallet_multisig_reuse_notice,
                                    signerLabel,
                                    fp,
                                    profile.name,
                                ),
                                kind = HintKind.SUCCESS,
                            )
                        }
                        editError?.let { HintCard(it, kind = HintKind.DANGER) }
                        MultisigPolicyReviewContent(
                            imported = imported,
                            network = profile.account.network,
                            showNetworkRow = true,
                            localLabel = stringResource(R.string.account_multisig_local_source, signerLabel),
                            isLocal = { cosigner ->
                                isLocalCosigner(
                                    cosigner = cosigner,
                                    localFingerprint = profile.account.masterFingerprint,
                                    localPath = profile.account.derivationPath,
                                    localXpub = profile.account.accountXpub,
                                )
                            },
                        )
                    }
                }
            }
            val index = selectedAddress
            val address = index?.let { rows.getOrNull(it - addressPage * 10) }
            if (index != null && address != null) {
                AddressQrSheet(
                    chain = chain,
                    index = index,
                    address = address,
                    derivationPath = profile.account.derivationPath,
                    visible = visible,
                    onDismiss = { selectedAddress = null },
                )
            }
            if (showUnconfiguredMultisigRisk) {
                MultisigPolicyRiskSheet(
                    onDismiss = { showUnconfiguredMultisigRisk = false },
                    onImportPolicy = {
                        showUnconfiguredMultisigRisk = false
                        startPolicyScan(PolicyScanPurpose.COMPLETE, DetailPage.OVERVIEW)
                    },
                    onContinueLimitedVerification = {
                        showUnconfiguredMultisigRisk = false
                        onSign(profile)
                    },
                )
            }
            managementProfile?.let { managedProfile ->
                WalletManagementSheets(
                    profile = managedProfile,
                    signerLabel = signerLabel,
                    busy = editBusy,
                    onRename = onRenameProfile,
                    onRemove = onDeleteProfile,
                    onDismiss = { managementProfile = null },
                )
            }
        }
    }
}
