# The separate release test APK calls these platform secret-boundary helpers.
-keep class org.oms.signer.session.SecretInputKt { *; }
# The separate release test APK exercises the card error mapping through UniFFI exceptions.
-keep class org.oms.signer.session.CardErrorsKt { *; }
-keep class org.oms.signer.session.CardErrorAction { *; }
-keep enum org.oms.signer.session.CardErrorActionKind { *; }
# Compiled `when` on enums ends in a throw the app itself never reaches, but the
# independently compiled test APK's `when` expressions still reference the class.
-keep class kotlin.NoWhenBranchMatchedException { *; }
# Separately compiled instrumentation must use the original null-check call signature.
-keepclassmembers,allowobfuscation class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
}
# UniFFI unsigned arguments also cross the independently compiled test boundary.
-keepclassmembers,allowobfuscation class kotlin.UByte { public static byte constructor-impl(byte); }
-keepclassmembers,allowobfuscation class kotlin.UShort { public static short constructor-impl(short); }
-keepclassmembers,allowobfuscation class kotlin.UInt {
    public static int constructor-impl(int);
    public static kotlin.UInt box-impl(int);
}
-keepclassmembers,allowobfuscation class kotlin.ULong {
    public static long constructor-impl(long);
    public static kotlin.ULong box-impl(long);
    public final long unbox-impl();
}
-keepclassmembers,allowobfuscation class kotlin.UInt { public final int unbox-impl(); }
# Stable public observation/action ABI for the independently compiled host test APK.
-keepclassmembers,allowobfuscation class org.oms.signer.MainActivity {
    public org.oms.signer.session.SessionController getSession();
    public boolean openSavedWalletProfile*(java.util.UUID);
}
-keepclassmembers class org.oms.signer.MainActivity {
    private org.oms.signer.WalletProfileHostCoordinator walletProfiles;
}
-keep,allowobfuscation class org.oms.signer.WalletProfileHostCoordinator { *; }
-keep,allowobfuscation class org.oms.signer.HomeViewPreference { *; }
-keep,allowobfuscation enum org.oms.signer.HomeViewMode { *; }
-keepclassmembers,allowobfuscation class org.oms.signer.session.SessionController {
    public static final int $stable;
    public kotlinx.coroutines.flow.StateFlow getState();
    public org.oms.signer.bindings.CardModel getSelectedCardModel();
    public void requestEnd();
    public void showCardTools();
    public void backFromCardActions();
    public boolean beginStartupRiskSave();
    public void finishStartupRiskSave(boolean);
    public void returnFromSession*(...);
}
-keepclassmembers,allowobfuscation class org.oms.signer.session.HostState {
    public static final int $stable;
    public org.oms.signer.session.HostPage getPage();
    public org.oms.signer.bindings.AppNetwork getHomeNetwork();
    public org.oms.signer.bindings.WalletSnapshot getWallet();
    public boolean getBusy();
    public boolean getForeground();
    public boolean getCardInitFinished();
    public boolean getStartupRiskAcknowledged();
    public org.oms.signer.session.Connectivity getConnectivity();
    public java.lang.String getFingerprint();
    public java.lang.String getReceiveAddress();
    public org.oms.signer.session.HostError getError();
    public boolean getEndConfirmation();
    public org.oms.signer.bindings.AccountExportView getAccountExport();
    public org.oms.signer.session.AddressBookUiState getAddressBook();
    public org.oms.signer.session.TransactionUiState getTransaction();
    public org.oms.signer.session.CardSessionUiState getCardSession();
    public org.oms.signer.session.CardRegistryUiState getCardRegistry();
    public org.oms.signer.session.CardPinManageView getCardPinManage();
}
-keep,allowobfuscation class org.oms.signer.session.HostState {
    public <init>(...);
}
-keep,allowobfuscation class org.oms.signer.session.Connectivity { *; }
-keep,allowobfuscation class org.oms.signer.session.SessionExitCopy { *; }
-keep,allowobfuscation class org.oms.signer.session.CardModelCopyKt { *; }
-keep,allowobfuscation class org.oms.signer.session.CardPinManageView { *; }
-keep,allowobfuscation enum org.oms.signer.session.CardPinManageStage { *; }
-keep,allowobfuscation class org.oms.signer.session.CardInitFlowKt { *; }
-keep,allowobfuscation enum org.oms.signer.session.HostPage { *; }
-keep,allowobfuscation enum org.oms.signer.session.HostError { *; }

# Stable public QR transport ABI exercised by the independent release test APK.
-keep class org.oms.signer.qr.QrCodecBridge { *; }
-keep class org.oms.signer.qr.QrImage { *; }
-keep class org.oms.signer.qr.UrEncoder { *; }
-keep class org.oms.signer.qr.UrCodecKt { *; }
-keep class org.oms.signer.camera.PublicQrScanner { *; }
-keep class org.oms.signer.camera.PublicScanResult** { *; }
# Public account/address state and callback ABI for independent release acceptance.
-keepclassmembers,allowobfuscation class org.oms.signer.session.SessionController {
    public void publicScanResult(org.oms.signer.camera.PublicScanResult);
}
-keep class org.oms.signer.session.AddressLookupView { *; }
-keep class org.oms.signer.qr.AccountQrKt {
    public static byte[] accountCbor(org.oms.signer.bindings.AccountExportView);
}
# Public frozen review observation ABI for independent release acceptance.
-keepclassmembers,allowobfuscation class org.oms.signer.session.SessionController {
    public void showPsbtScanner();
    public void scanFailed(java.lang.String);
    public boolean prepareExternalUi();
    public void endSession(boolean, boolean, boolean);
    public static void endSession$default(org.oms.signer.session.SessionController, boolean, boolean, boolean, int, java.lang.Object);
    public void changeAccount-**(...);
}
-keep class org.oms.signer.session.RejectionView { *; }
# Lifecycle acceptance observes the production camera and dispatches normal owner actions.
-keepclassmembers,allowobfuscation class org.oms.signer.session.HostState {
    public boolean getScanCameraRunning();
    public org.oms.signer.session.ScanFailure getScanError();
}
-keep,allowobfuscation class org.oms.signer.session.ScanFailure** { *; }
-keepclassmembers,allowobfuscation class org.oms.signer.session.SessionController {
    public void leaveScanner();
    public void background();
    public void confirmAndSign-**(...);
}
# Release card lifecycle instrumentation calls these production owner boundaries directly.
-keepclassmembers,allowobfuscation class org.oms.signer.session.SessionController {
    public boolean submitCardPin(byte[]);
}
# Card initialization pages are driven by the independent release test APK through public state.
-keepclassmembers,allowobfuscation class org.oms.signer.session.SessionController {
    public org.oms.signer.session.CardInitFlow getCardInit();
}
-keepclassmembers,allowobfuscation class org.oms.signer.session.HostState {
    public org.oms.signer.session.CardInitView getCardInit();
}
-keepclassmembers,allowobfuscation class org.oms.signer.session.CardInitFlow {
    public int displayedWord(int);
    public void onChannel(org.oms.signer.bindings.CardChannel, long);
}
# The independent test APK substitutes only its scripted setup channel.
-keepclassmembers class org.oms.signer.session.CardInitFlow {
    private final org.oms.signer.session.CardInitPorts ports;
}
# The 0.16 reset test substitutes the port factory through this private field.
-keepclassmembers class org.oms.signer.session.CardResetFlow {
    private final kotlin.jvm.functions.Function0 create;
    private org.oms.signer.session.CardResetPort session;
}
# Opt-in UI snapshots substitute frozen state through this private holder.
-keepclassmembers class org.oms.signer.session.SessionController {
    private final kotlinx.coroutines.flow.MutableStateFlow mutableState;
}
-keep interface org.oms.signer.session.CardInitPorts { *; }
-keep interface org.oms.signer.session.CardSetupPort { *; }
# The independent test APK substitutes scripted generation and entropy ports, so the
# shrinker must not merge these interfaces into their single production implementation.
-keep interface org.oms.signer.session.CardEntropyPort { *; }
-keep interface org.oms.signer.session.CardInitGenerationPort { *; }
-keep interface org.oms.signer.session.CardInitBackupPort { *; }
-keep interface org.oms.signer.session.CardInitMaterialPort { *; }
-keep interface org.oms.signer.session.CardInitSessionPort { *; }
-keep interface org.oms.signer.session.CardResetPort { *; }
-keep class org.oms.signer.session.FfiCardInitPorts { *; }
# Reset acceptance uses only public flow actions and scripted channels in the test APK.
-keep class org.oms.signer.session.CardResetFlow { public *; }
-keep class org.oms.signer.session.CardResetView { public *; }
-keep enum org.oms.signer.session.CardResetStage { *; }
-keepclassmembers class org.oms.signer.session.SessionController {
    public org.oms.signer.session.CardResetFlow getCardReset();
}
-keepclassmembers class org.oms.signer.session.HostState {
    public org.oms.signer.session.CardResetView getCardReset();
}
# Only the test APK replaces these private platform fields to isolate physical NFC.
-keepclassmembers class org.oms.signer.MainActivity {
    private org.oms.signer.card.NfcReaderController nfcReader;
}
-keep class org.oms.signer.card.NfcReaderController {
    public *;
    private final org.oms.signer.card.NfcReaderPlatform platform;
    private final org.oms.signer.card.IsoDepTransportFactory transportFactory;
}
-keep interface org.oms.signer.card.NfcReaderPlatform { *; }
-keep interface org.oms.signer.card.NfcTagHandle { *; }
-keep interface org.oms.signer.card.IsoDepTransportFactory { *; }
-keep interface org.oms.signer.card.IsoDepTransport { *; }
-keep enum org.oms.signer.card.NfcAvailability { *; }
-keep,allowobfuscation class org.oms.signer.session.CardInitView { *; }
# The independent test APK asserts on the 0.16 notice problem and entropy availability.
-keep class org.oms.signer.session.CardInitNotice { *; }
-keep enum org.oms.signer.session.CardInitProblem { *; }
-keep,allowobfuscation enum org.oms.signer.session.CardInitStage { *; }
-keepclassmembers,allowobfuscation interface kotlinx.coroutines.flow.MutableStateFlow {
    public void setValue(java.lang.Object);
}
-keepclassmembers,allowobfuscation class org.oms.signer.session.HostState {
    public org.oms.signer.session.AccountSelection getAccountSelection();
    public boolean getKeycardResetIntent();
    public org.oms.signer.session.KeycardManageView getKeycardManage();
    public org.oms.signer.session.KeycardCredentialView getKeycardCredentials();
    public org.oms.signer.session.KeycardSetupView getKeycardSetup();
    public org.oms.signer.session.HostState copy*(...);
    public static org.oms.signer.session.HostState copy*$default(...);
}
-keep,allowobfuscation class org.oms.signer.session.AddressBookUiState { *; }
-keep,allowobfuscation class org.oms.signer.session.TransactionUiState { *; }
-keep,allowobfuscation class org.oms.signer.session.CardSessionUiState { *; }
-keep,allowobfuscation class org.oms.signer.session.CardRegistryUiState { *; }
-keep,allowobfuscation class org.oms.signer.session.AccountSelection { *; }
-keep,allowobfuscation class org.oms.signer.session.CardWalletReference { *; }
-keep,allowobfuscation class org.oms.signer.session.KeycardCredentialView { *; }
-keep,allowobfuscation enum org.oms.signer.session.KeycardCredentialStage { *; }
-keep,allowobfuscation class org.oms.signer.session.KeycardManageView { *; }
-keep,allowobfuscation enum org.oms.signer.session.KeycardManageStage { *; }
-keep,allowobfuscation class org.oms.signer.session.KeycardSetupView { *; }
-keep,allowobfuscation enum org.oms.signer.session.KeycardSetupStage { *; }
-keep,allowobfuscation class org.oms.signer.bindings.KeycardCredentialStatus { *; }
-keep,allowobfuscation class org.oms.signer.session.AndroidRegistryFile { *; }
-keep,allowobfuscation class org.oms.signer.session.AndroidKeycardSetupJournal { *; }
-keep,allowobfuscation class org.oms.signer.session.CardIdentityRegistry { *; }
-keep,allowobfuscation class org.oms.signer.session.CardIdentityRecord { *; }
-keep,allowobfuscation enum org.oms.signer.session.CardIdentityRecordSource { *; }

# The separate test APK constructs public wallet fixtures and hands them to the session activity.
-keep,allowobfuscation class org.oms.signer.session.WalletEnrollmentResult {
    public <init>(...);
    public org.oms.signer.bindings.PublicWalletAccount getAccount();
    public org.oms.signer.session.WalletSignerBinding getBinding();
}
-keep,allowobfuscation class org.oms.signer.session.WalletSignerBinding {
    public <init>(java.lang.String, org.oms.signer.bindings.CardModel);
    public java.lang.String getCardIdentityPublicKeyHex();
    public org.oms.signer.bindings.CardModel getCardModel();
}
-keep,allowobfuscation class org.oms.signer.session.WalletProfile { *; }
-keep,allowobfuscation enum org.oms.signer.session.WalletProfileStage { *; }
-keep,allowobfuscation class org.oms.signer.session.WalletProfileStartup { *; }
-keep,allowobfuscation class org.oms.signer.session.WalletProfileStartupState { *; }
-keep,allowobfuscation class org.oms.signer.session.AndroidWalletProfileFile { *; }
-keepclassmembers,allowobfuscation class org.oms.signer.session.SessionController {
    public void setSelectedProfile*(org.oms.signer.session.WalletEnrollmentResult);
}
-keep,allowobfuscation interface org.oms.signer.session.CardIdentityStorage { *; }
-keep,allowobfuscation interface org.oms.signer.session.CardIdentityCrypto { *; }
-keep,allowobfuscation class org.oms.signer.session.AndroidCardIdentityCrypto { public <init>(); }
-keep,allowobfuscation class org.oms.signer.session.EncryptedCardIdentityStorage {
    public <init>(org.oms.signer.session.RegistryFile, org.oms.signer.session.CardIdentityCrypto);
}
-keep,allowobfuscation class org.oms.signer.SessionHandoff { *; }
-keepclassmembers class org.oms.signer.SessionHandoff {
    private org.oms.signer.SessionResult result;
}
-keep,allowobfuscation class org.oms.signer.SessionLifetime { *; }
-keep,allowobfuscation class org.oms.signer.SessionResult { *; }
-keep,allowobfuscation class org.oms.signer.SessionCardStorage { *; }
-keep,allowobfuscation class org.oms.signer.SessionHandoffKt { *; }
# The independent test APK checks retired action codes before a Binder is registered.
-keep,allowobfuscation class org.oms.signer.SessionLaunchBridgeKt {
    public static org.oms.signer.PendingSessionLaunch registerSessionHandoff(android.content.Intent, android.os.Bundle, android.os.Handler, kotlin.jvm.functions.Function0);
}
# Public UI-only fixture entry points rendered directly by the independent release test APK.
-keep,allowobfuscation class org.oms.signer.ui.CameraPermission { *; }
-keep,allowobfuscation class org.oms.signer.ui.SignerAppKt { *; }
-keep,allowobfuscation class org.oms.signer.ui.ComponentsKt { *; }
-keep,allowobfuscation class org.oms.signer.ui.ThemeKt { *; }
-keep,allowobfuscation class org.oms.signer.ui.WalletSharedComponentsKt { *; }
-keep,allowobfuscation class org.oms.signer.ui.CardScreensKt { *; }
-keep,allowobfuscation class org.oms.signer.ui.WalletScreensKt { *; }
-keep,allowobfuscation class org.oms.signer.ui.WalletWorkbenchKt { *; }
-keep,allowobfuscation class org.oms.signer.ui.CardInitScreensKt { *; }
-keep,allowobfuscation class org.oms.signer.ui.CardResetScreensKt { *; }
-keep,allowobfuscation class org.oms.signer.ui.HostChromeKt { *; }

# Localization resources and i18n helpers referenced by the independent release test APK.
-keep class org.oms.signer.R$string { *; }
-keep class org.oms.signer.R$plurals { *; }
-keep class org.oms.signer.i18n.CardText { *; }
-keep class org.oms.signer.i18n.UiMessages { *; }
-keep class org.oms.signer.i18n.AppLanguage { *; }
-keep class org.oms.signer.i18n.AppLanguages { *; }
-keep interface org.oms.signer.session.CardInitHost { *; }
-keepclassmembers,allowobfuscation class org.oms.signer.session.SessionController {
    public org.oms.signer.session.CardInitHost getCardInitHost*();
    public void setActiveCardInit*(org.oms.signer.session.CardInitFlow);
}

# Calls made by the separately compiled language, navigation and Compose UI tests.
-keep,allowobfuscation,allowaccessmodification class kotlin.text.Regex { *; }
-keep class kotlin.TuplesKt { *; }
-keep class kotlin.Pair { *; }
-keep,allowobfuscation,allowaccessmodification class kotlin.collections.CollectionsKt
-keep,allowobfuscation,allowaccessmodification class kotlin.collections.CollectionsKt__CollectionsKt {
    public static java.util.List emptyList();
    public static java.util.List listOf(java.lang.Object[]);
}
-keep,allowobfuscation,allowaccessmodification class androidx.compose.runtime.SnapshotIntStateKt { *; }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.runtime.SnapshotIntStateKt__SnapshotIntStateKt { *; }
-keep,allowobfuscation,allowaccessmodification interface androidx.compose.runtime.IntState { *; }
-keep,allowobfuscation,allowaccessmodification interface androidx.compose.runtime.MutableIntState { *; }
-keep,allowobfuscation,allowaccessmodification class kotlin.collections.CollectionsKt___CollectionsKt {
    public static boolean contains(java.lang.Iterable, java.lang.Object);
    public static java.lang.Object last(java.util.List);
}
-keepclassmembers,allowobfuscation class org.oms.signer.session.CardInitFlow {
    public <init>(...);
}

# Compose calls emitted into the card-language fixture's standalone composition.
-keep,allowobfuscation,allowaccessmodification class androidx.activity.compose.ComponentActivityKt { public static *** setContent*(...); }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.foundation.ScrollKt { public static *** rememberScrollState(...); }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.runtime.ComposablesKt { public static *** getCurrentCompositeKeyHashCode(...); public static *** invalidApplier(...); }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.runtime.CompositionLocalKt { public static *** CompositionLocalProvider(...); }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.runtime.Updater { public static *; }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.runtime.ComposerKt { public static *** *Trace*(...); public static *** trace*(...); public static *** sourceInformation*(...); }
-keep,allowobfuscation,allowaccessmodification interface androidx.compose.runtime.Composer { public *; }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.runtime.Composer$Companion { public *; }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.runtime.ProvidableCompositionLocal { public *; }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.runtime.internal.ComposableLambdaKt { public static *; }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.ui.ComposedModifierKt { public static *** materializeModifier(...); }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.ui.Alignment$Companion { public *** getTopStart(); }
-keep,allowobfuscation,allowaccessmodification interface androidx.compose.ui.Alignment { public static ** Companion; }
-keep,allowobfuscation,allowaccessmodification interface androidx.compose.ui.Modifier { public static ** Companion; }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.ui.semantics.SemanticsProperties_androidKt { public static *** setTestTagsAsResourceId(...); }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.ui.node.ComposeUiNode$Companion { public *; }
-keep,allowobfuscation,allowaccessmodification class androidx.compose.ui.semantics.SemanticsModifierKt { public static *** semantics*(...); }
-keep,allowobfuscation,allowaccessmodification class kotlin.jvm.internal.Ref$ObjectRef { public *; }
-keepclassmembers class androidx.compose.runtime.ProvidedValue { public static int $stable; }
-keepclassmembers class org.oms.signer.card.NfcReaderState { public static int $stable; }

# Restore the exact saved locale after the instrumented process has exited.
-keep,allowobfuscation,allowaccessmodification class kotlin.text.StringsKt__StringsJVMKt {
    public static boolean startsWith$default(java.lang.String, java.lang.String, boolean, int, java.lang.Object);
}
-keep,allowobfuscation,allowaccessmodification class kotlin.text.StringsKt__StringsKt {
    public static java.lang.String removePrefix(java.lang.String, java.lang.CharSequence);
}

# Review UI instrumentation checks localized warning text produced by ReviewScreenKt.
-keep class org.oms.signer.ui.transaction.ReviewScreenKt {
    public static java.lang.String reviewWarningText*(...);
}
