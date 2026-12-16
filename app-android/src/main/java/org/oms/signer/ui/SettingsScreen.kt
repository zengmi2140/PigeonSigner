package org.oms.signer.ui

import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest
import java.util.Locale
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import org.oms.signer.R
import org.oms.signer.bindings.AppNetwork
import org.oms.signer.i18n.AppLanguage
import org.oms.signer.i18n.AppLanguages
import org.oms.signer.session.WalletProfileStage
import org.oms.signer.session.WalletProfileStartupState

internal enum class SettingsPage(val titleRes: Int) {
    ROOT(R.string.common_settings),
    USAGE(R.string.settings_page_usage),
    SAFETY(R.string.settings_page_safety),
    ABOUT(R.string.settings_page_about),
    LICENSES(R.string.settings_page_licenses);
    fun parent(): SettingsPage? = when (this) {
        ROOT -> null
        LICENSES -> ABOUT
        else -> ROOT
    }
}

/** Local preferences and help, without network access. */
@Composable internal fun SettingsScreen(
    page: SettingsPage,
    version: String,
    strictFeeVerification: Boolean,
    enabled: Boolean,
    onStrictFeeVerification: (Boolean) -> Unit,
    walletProfileState: WalletProfileStartupState?,
    homeNetwork: AppNetwork = AppNetwork.BITCOIN,
    canSwitchNetwork: Boolean = enabled,
    onSelectHomeNetwork: (AppNetwork) -> Unit = {},
    passwordToggleBusy: Boolean = false,
    passwordToggleError: String? = null,
    onTogglePasswordProtection: (Boolean) -> Unit = {},
    open: (SettingsPage) -> Unit,
) {
    Page(spacing = 12.dp) {
        when (page) {
            SettingsPage.ROOT -> {
                GroupLabel(stringResource(R.string.settings_group_security))
                SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                    val passwordProtected = walletProfileState?.passwordProtectionEnabled == true
                    PreferenceRow(
                        icon = IconKind.SETTINGS_LOCK,
                        title = stringResource(R.string.settings_password_protection),
                        subtitle = stringResource(R.string.settings_password_protection_summary),
                    ) {
                        SettingsSwitch(
                            passwordProtected,
                            enabled && walletProfileState?.stage == WalletProfileStage.Open && !passwordToggleBusy,
                            onTogglePasswordProtection,
                        )
                    }
                    Hairline(46.dp)
                    PreferenceRow(
                        icon = IconKind.SHIELD_CHECK,
                        title = stringResource(R.string.settings_strict_fee),
                        subtitle = stringResource(R.string.settings_strict_fee_summary),
                    ) {
                        SettingsSwitch(strictFeeVerification, enabled, onStrictFeeVerification)
                    }
                    Hairline(46.dp)
                    PreferenceRow(icon = IconKind.NETWORK, title = stringResource(R.string.settings_network)) {
                        Row(
                            Modifier.clip(AppShape.Pill).background(NeutralBg).padding(3.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(3.dp),
                        ) {
                            NetworkSegment(
                                stringResource(R.string.settings_network_mainnet),
                                homeNetwork == AppNetwork.BITCOIN,
                                BrandBlue,
                                canSwitchNetwork,
                                compact = true,
                            ) { onSelectHomeNetwork(AppNetwork.BITCOIN) }
                            NetworkSegment(
                                stringResource(R.string.settings_network_signet),
                                homeNetwork == AppNetwork.SIGNET,
                                WarningAccent,
                                canSwitchNetwork,
                                compact = true,
                            ) { onSelectHomeNetwork(AppNetwork.SIGNET) }
                        }
                    }
                    Hairline(46.dp)
                    LanguagePreferenceRow()
                }
                passwordToggleError?.let { HintCard(it, kind = HintKind.DANGER) }
                if (walletProfileState?.authenticationUnavailable == true) {
                    Tiny(stringResource(R.string.settings_system_auth_unavailable))
                }
                GroupLabel(stringResource(R.string.settings_group_help_about))
                SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                    PreferenceRow(
                        icon = IconKind.SETTINGS_LIST,
                        title = stringResource(R.string.settings_page_usage),
                        subtitle = stringResource(R.string.settings_usage_summary),
                        testTag = "settings_usage",
                        onClick = { open(SettingsPage.USAGE) },
                    )
                    Hairline(46.dp)
                    PreferenceRow(
                        icon = IconKind.SETTINGS_WARNING,
                        title = stringResource(R.string.settings_page_safety),
                        subtitle = stringResource(R.string.settings_safety_summary),
                        testTag = "settings_safety",
                        onClick = { open(SettingsPage.SAFETY) },
                    )
                    Hairline(46.dp)
                    PreferenceRow(
                        icon = IconKind.PIGEON,
                        title = stringResource(R.string.settings_page_about),
                        subtitle = stringResource(R.string.settings_about_version_summary, version),
                        brand = true,
                        testTag = "settings_about",
                        onClick = { open(SettingsPage.ABOUT) },
                    )
                }
            }
            SettingsPage.USAGE -> {
                val steps = listOf(
                    Triple("1", stringResource(R.string.help_usage_step1_title), stringResource(R.string.help_usage_step1_body)),
                    Triple("2", stringResource(R.string.help_usage_step2_title), stringResource(R.string.help_usage_step2_body)),
                    Triple("3", stringResource(R.string.help_usage_step3_title), stringResource(R.string.help_usage_step3_body)),
                    Triple("4", stringResource(R.string.help_usage_step4_title), stringResource(R.string.help_usage_step4_body)),
                )
                SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                    steps.forEachIndexed { index, (number, title, body) ->
                        if (index > 0) Hairline(34.dp)
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 13.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Text(
                                "$number.",
                                Modifier.width(22.dp).padding(top = 1.dp),
                                fontFamily = FontFamily.Monospace,
                                style = AppText.Body.copy(fontWeight = FontWeight.Bold),
                                color = DeepInk,
                            )
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(title, style = AppText.BodyStrong, color = DeepInk)
                                Text(body, style = AppText.Secondary, color = TextSecondary)
                            }
                        }
                    }
                }
            }
            SettingsPage.SAFETY -> {
                Sub(stringResource(R.string.help_safety_intro))
                safetyTopics.forEachIndexed { index, topic ->
                    Disclosure(
                        stringResource(topic.titleRes),
                        topic.paragraphResIds.map { stringResource(it) },
                        initiallyOpen = index == 0,
                        strongTitle = true,
                    )
                }
            }
            SettingsPage.ABOUT -> {
                val context = LocalContext.current
                val certFingerprint = remember(context) { apkSigningSha256(context) }
                SubtleCard {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            Modifier.size(60.dp).clip(RoundedCornerShape(16.dp)).background(Color.Black),
                            contentAlignment = Alignment.Center,
                        ) {
                            Image(painterResource(R.drawable.brand_pigeon), contentDescription = null, modifier = Modifier.size(60.dp))
                        }
                        Text("Pigeon Signer", style = AppText.H1, color = DeepInk)
                        Sub(stringResource(R.string.settings_about_tagline), center = true)
                    }
                }
                SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                    KeyValue(stringResource(R.string.settings_version_label), version, mono = false)
                    Hairline()
                    KeyValue(stringResource(R.string.settings_page_licenses), "MIT / Apache-2.0", mono = false)
                }
                SubtleCard {
                    Text(stringResource(R.string.settings_certificate_fingerprint_title), style = AppText.Secondary, color = TextTertiary)
                    CertificateFingerprint(certFingerprint, Modifier.testTag("settings_certificate_fingerprint"))
                }
                SubtleCard(spacing = 0.dp, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
                    PreferenceRow(
                        icon = IconKind.LIST,
                        title = stringResource(R.string.settings_page_licenses),
                        subtitle = stringResource(R.string.settings_license_summary),
                        testTag = "settings_licenses",
                        onClick = { open(SettingsPage.LICENSES) },
                    )
                }
            }
            SettingsPage.LICENSES -> LicenseContents()
        }
    }
}

@Composable private fun GroupLabel(text: String) {
    Text(
        text,
        Modifier.fillMaxWidth().padding(start = 4.dp),
        style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold),
        color = TextTertiary,
    )
}

/** One inset row: 34dp icon well, title, optional subtitle and a trailing control. */
@Composable private fun PreferenceRow(
    icon: IconKind,
    title: String,
    subtitle: String? = null,
    brand: Boolean = false,
    testTag: String? = null,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit = { Icon(IconKind.CHEVRON, Color(0xff94a3b8), size = 18.dp) },
) {
    Row(
        Modifier.fillMaxWidth()
            .then(
                if (onClick != null) Modifier.clip(AppShape.Control)
                    .clickable(role = Role.Button, onClick = onClick)
                    .semantics { contentDescription = title }
                else Modifier,
            )
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(34.dp).clip(AppShape.Small)
                .background(if (brand) Color.Black else IconWellBg),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, if (brand) Color.White else DeepInk, size = if (brand) 34.dp else 15.dp)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(title, style = AppText.BodyStrong, color = DeepInk)
            subtitle?.let { Text(it, style = AppText.Caption, color = TextTertiary) }
        }
        trailing()
    }
}

@Composable private fun LanguagePreferenceRow() {
    var open by remember { mutableStateOf(false) }
    BackHandler(enabled = open) { open = false }
    val context = LocalContext.current
    val activity = LocalActivity.current
    val selected = remember(context) { AppLanguages.current(context) }
    var saveFailed by remember { mutableStateOf(false) }
    PreferenceRow(
        icon = IconKind.GLOBE,
        title = stringResource(R.string.settings_language_title),
        testTag = "settings_language",
        onClick = { open = !open },
    ) {
        Box {
            Box(
                Modifier.clip(AppShape.Control)
                    .background(IconWellBg)
                    .border(1.dp, Hair, AppShape.Control)
                    .padding(horizontal = 10.dp, vertical = 5.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(selected.nativeName, style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold), color = DeepInk)
                    Box(Modifier.rotate(if (open) 180f else 0f)) {
                        Icon(IconKind.CHEVRON_DOWN, TextTertiary, size = 14.dp)
                    }
                }
            }
            DropdownMenu(
                expanded = open,
                onDismissRequest = { open = false },
                properties = PopupProperties(focusable = false),
                modifier = Modifier.width(196.dp),
                shape = RoundedCornerShape(16.dp),
                containerColor = SurfaceWhite,
            ) {
                val choices = if (AppLanguages.enabled) AppLanguage.entries
                    else listOf(AppLanguage.SIMPLIFIED_CHINESE, AppLanguage.ENGLISH)
                for (language in choices) {
                    val active = language == selected
                    val available = AppLanguages.enabled || active
                    DropdownMenuItem(
                        text = {
                            Text(
                                language.nativeName,
                                fontSize = 13.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) BrandBlue else if (available) DeepInk else TextTertiary,
                            )
                        },
                        trailingIcon = {
                            if (active) {
                                Icon(IconKind.CHECK, BrandBlue, size = 16.dp)
                            } else if (!available) {
                                Text(
                                    stringResource(R.string.settings_language_pending),
                                    Modifier.clip(AppShape.Pill).background(NeutralBg).padding(horizontal = 7.dp, vertical = 2.dp),
                                    style = AppText.Caption.copy(fontWeight = FontWeight.SemiBold),
                                    color = TextTertiary,
                                )
                            }
                        },
                        modifier = (if (active) Modifier.padding(horizontal = 6.dp)
                            .clip(RoundedCornerShape(10.dp)).background(InfoBg) else Modifier)
                            .testTag("settings_language_option_${language.name.lowercase(Locale.ROOT)}"),
                        enabled = available,
                        onClick = {
                            open = false
                            if (AppLanguages.enabled) {
                                saveFailed = !AppLanguages.select(context, language)
                                // Framework locale changes recreate the activity on API 33+.
                                if (!saveFailed && !active && Build.VERSION.SDK_INT < 33) activity?.recreate()
                            }
                        },
                    )
                }
            }
        }
    }
    if (saveFailed) HintCard(stringResource(R.string.settings_language_save_error), kind = HintKind.DANGER)
}

@Composable private fun CertificateFingerprint(fingerprint: String?, modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxWidth().clip(AppShape.Small).background(IconWellBg).padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        if (fingerprint == null) {
            Text(stringResource(R.string.settings_certificate_unavailable), style = AppText.Secondary, color = TextTertiary)
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                for (row in fingerprint.chunked(16)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (group in row.chunked(4)) {
                            Text(
                                group,
                                Modifier.weight(1f),
                                fontFamily = FontFamily.Monospace,
                                style = AppText.Secondary.copy(fontWeight = FontWeight.SemiBold),
                                color = DeepInk,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
        }
    }
}

private data class LicenseSection(val owners: String, val text: String)
private data class LicenseRead(val sections: List<LicenseSection>, val incomplete: Boolean)

@Composable private fun LicenseContents() {
    val context = LocalContext.current
    val read = remember(context) {
        val sections = mutableListOf<LicenseSection>()
        var incomplete = false
        try {
            val index = org.json.JSONObject(context.assets.open("licenses/index.json").bufferedReader().use { it.readText() })
            val owners = linkedMapOf<String, MutableList<String>>()
            for (kind in listOf("rust", "maven")) {
                val entries = index.getJSONArray(kind)
                for (position in 0 until entries.length()) {
                    val entry = entries.getJSONObject(position)
                    val owner = if (kind == "rust") entry.getString("crate") + " " + entry.getString("version") else entry.getString("artifact")
                    val notices = entry.getJSONArray("notices")
                    for (file in 0 until notices.length()) owners.getOrPut(notices.getString(file)) { mutableListOf() }.add(owner)
                }
            }
            val additional = index.getJSONArray("additional_notices")
            for (position in 0 until additional.length()) {
                val path = additional.getString(position)
                owners.getOrPut(path) { mutableListOf() }.add(path.substringAfterLast('/'))
            }
            owners.getOrPut(index.getString("apache_license")) { mutableListOf() }.add("Apache-2.0")
            owners.forEach { (path, names) ->
                try {
                    sections.add(LicenseSection(names.distinct().joinToString(" / "), context.assets.open("licenses/$path").bufferedReader().use { it.readText() }))
                } catch (_: Exception) { incomplete = true }
            }
            sections.add(LicenseSection("", index.getString("mpl_source")))
        } catch (_: Exception) { incomplete = true }
        LicenseRead(sections, incomplete)
    }
    val brandSections = cardBrandNotices.map { notice ->
        LicenseSection(stringResource(notice.titleRes), stringResource(notice.bodyRes))
    }
    val translatedSections = read.sections.map { section ->
        if (section.owners.isEmpty()) section.copy(owners = stringResource(R.string.settings_mpl_source)) else section
    }
    val sections = translatedSections + brandSections
    if (read.incomplete) HintCard(stringResource(R.string.settings_license_incomplete), kind = HintKind.WARNING)
    sections.forEachIndexed { index, section ->
        val items = remember(section.owners) { section.owners.split(" / ") }
        val primaryTitle = if (items.size <= 2) section.owners
            else pluralStringResource(R.plurals.settings_license_component_many, items.size, items[0], items.size)
        var open by remember(section.owners) { mutableStateOf(index == 0) }
        val disclosureState = stringResource(
            if (open) R.string.common_expanded else R.string.common_collapsed,
        )
        SubtleCard(
            spacing = 6.dp,
            contentPadding = PaddingValues(horizontal = 15.dp, vertical = 4.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .clip(AppShape.Control).clickable(role = Role.Button) { open = !open }
                    .testTag("settings_license_item_$index")
                    .semantics {
                        contentDescription = primaryTitle
                        stateDescription = disclosureState
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    primaryTitle,
                    Modifier.weight(1f),
                    style = AppText.Body.copy(fontWeight = FontWeight.SemiBold),
                    color = DeepInk,
                )
                DisclosureChevron(open)
            }
            if (open) {
                Column(Modifier.padding(bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (items.size > 2) {
                        Tiny(stringResource(R.string.settings_license_component_summary, section.owners))
                    }
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .clip(AppShape.Small)
                            .background(IconWellBg)
                            .padding(12.dp),
                    ) {
                        Text(
                            section.text.trim(),
                            style = AppText.Caption.copy(fontFamily = FontFamily.Monospace),
                            color = TextPrimary,
                        )
                    }
                }
            }
        }
    }
}

internal data class SafetyTopic(
    val titleRes: Int,
    val paragraphResIds: List<Int>,
)

internal val safetyTopics = listOf(
    SafetyTopic(R.string.help_safety_topic1_title, listOf(
        R.string.help_safety_topic1_p1, R.string.help_safety_topic1_p2,
        R.string.help_safety_topic1_p3, R.string.help_safety_topic1_p4,
    )),
    SafetyTopic(R.string.help_safety_topic2_title, listOf(
        R.string.help_safety_topic2_p1, R.string.help_safety_topic2_p2,
    )),
    SafetyTopic(R.string.help_safety_topic3_title, listOf(
        R.string.help_safety_topic3_p1, R.string.help_safety_topic3_p2,
        R.string.help_safety_topic3_p3, R.string.help_safety_topic3_p4,
        R.string.help_safety_topic3_p5, R.string.help_safety_topic3_p6,
    )),
    SafetyTopic(R.string.help_safety_topic4_title, listOf(
        R.string.help_safety_topic4_p1, R.string.help_safety_topic4_p2,
        R.string.help_safety_topic4_p3, R.string.help_safety_topic4_p4,
        R.string.help_safety_topic4_p5,
    )),
    SafetyTopic(R.string.help_safety_topic5_title, listOf(
        R.string.help_safety_topic5_p1, R.string.help_safety_topic5_p2,
        R.string.help_safety_topic5_p3, R.string.help_safety_topic5_p4,
        R.string.help_safety_topic5_p5, R.string.help_safety_topic5_p6,
    )),
    SafetyTopic(R.string.help_safety_topic6_title, listOf(
        R.string.help_safety_topic6_p1, R.string.help_safety_topic6_p2,
        R.string.help_safety_topic6_p3, R.string.help_safety_topic6_p4,
    )),
    SafetyTopic(R.string.help_safety_topic7_title, listOf(
        R.string.help_safety_topic7_p1, R.string.help_safety_topic7_p2,
        R.string.help_safety_topic7_p3, R.string.help_safety_topic7_p4,
    )),
    SafetyTopic(R.string.help_safety_topic8_title, listOf(
        R.string.help_safety_topic8_p1, R.string.help_safety_topic8_p2,
        R.string.help_safety_topic8_p3,
    )),
)

/** Lowercase-free uppercase SHA-256 of the signing certificate, 64 hex characters. */
@Suppress("DEPRECATION")
private fun apkSigningSha256(context: android.content.Context): String? = runCatching {
    val pm = context.packageManager
    val certs = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        val info = pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        val signingInfo = info.signingInfo ?: return null
        if (signingInfo.hasMultipleSigners()) signingInfo.apkContentsSigners else signingInfo.signingCertificateHistory
    } else {
        pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES).signatures
    }
    val certBytes = certs?.firstOrNull()?.toByteArray() ?: return null
    val digest = MessageDigest.getInstance("SHA-256").digest(certBytes)
    digest.joinToString("") { "%02X".format(Locale.ROOT, it) }
}.getOrNull()

@Composable private fun SettingsSwitch(checked: Boolean, enabled: Boolean, onToggle: (Boolean) -> Unit) {
    Switch(
        checked = checked,
        onCheckedChange = onToggle,
        enabled = enabled,
        colors = SwitchDefaults.colors(
            checkedThumbColor = SurfaceWhite,
            checkedTrackColor = BrandBlue,
            uncheckedThumbColor = SurfaceWhite,
            uncheckedTrackColor = Line,
            uncheckedBorderColor = Color.Transparent,
        ),
    )
}
