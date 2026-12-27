# Android 界面本地化

> **读者**：编写、翻译或审查 Android 界面文案与资源的开发者、译者和 Agent。

本文维护 Android 界面语言匹配与系统回退契约、资源接入、术语与新增语言流程。排版与屏幕适配见 [UI 设计规范](../design/ui-guidelines.md#10-多语言与屏幕适配)，验证入口见 [Android 设备验收](testing/android-device-testing.md#5-界面语言)。

## 1. 语言选择与系统回退契约

- 设置沿用现有语言入口，只列 `English` 和 `简体中文`，以各自语言自称。未手选时标示当前实际语言，点选当前项也成为显式选择。应用内无自动、跟随系统或重置项。Android 自行管理的系统菜单沿用平台行为。
- 首次安装、旧版升级且无显式选择、以及以后每次无显式选择的启动，只解析未经应用覆盖的系统第一语言。英语各地区映射为 English。中文先判显式脚本，`Hans` 映射为简体中文，`Hant` 与其他显式中文脚本回退 English。无脚本时，裸 `zh` 及 `CN`、`SG` 映射为简体中文，其他中文地区回退 English。未支持、空值和异常均回退 English。资源解析使用单一有效应用语言，禁止依赖系统次选语言回退。自动结果不写入显式偏好。
- Android 26–32 使用应用持久化的显式偏好，主进程和新建 `:session` 读取同一权威值。Android 33+ 以系统应用语言为显式选择来源，应用内手选与系统设置双向同步。系统清空后没有显式选择，按当前系统首选重算，不从旧应用缓存恢复。系统 locale 列表与应用 locale 列表分别读取，防止把框架合并后的列表误当系统首选。两个进程显示一致。平台 API 参见 [Android 应用语言](https://developer.android.com/guide/topics/resources/app-languages)和 [LocaleManager](https://developer.android.com/reference/android/app/LocaleManager)。
- 界面文案由离线内置 Android 原生资源提供，默认英文完整，简体中文逐项齐备。两套资源与语言注册声明随包发布，不下载翻译、不联网、不引入翻译 SDK。语言选择只影响展示。助记词及词序、PIN／PUK、密码短语、用户命名、地址、路径、指纹、描述符、金额和费率格式及 PSBT／二维码字节保持原样。语言重建遵循[安全模型](../02-threat-model.md)的清理、重锁与窗口保护规则，不恢复秘密或失效授权。

| 场景 | Android 26–32 | Android 33+ |
| --- | --- | --- |
| 首装或从无语言功能的版本升级，系统首选 `en-US` 或 `en-GB` | English，未手选 | English，系统应用语言为空 |
| 无手选，首选 `zh`、`zh-CN`、`zh-SG` 或 `zh-Hans` | 简体中文 | 简体中文 |
| 无手选，首选 `zh-Hant`、`zh-TW`、`zh-HK` 或 `zh-MO` | English | English |
| 无手选，首选 `zh-Hans-TW` 或 `zh-Hant-CN` | 分别为简体中文、English | 分别为简体中文、English |
| 无手选，首选 `es`，次选 `zh-CN`，或首选为空／异常 | English | English |
| 在简中界面手选 English，或在英文界面手选简体中文 | 立即更新并写入应用偏好 | 立即更新并同步系统应用语言 |
| 手选当前显示项，改系统首选后冷启动 | 继续显示手选语言 | 继续显示手选语言 |
| 从未手选，系统首选从 `en` 改为 `zh-CN` 后冷启动 | 简体中文，无显式偏好 | 简体中文，系统应用语言仍为空 |
| 从系统设置将应用语言由 English 改为简体中文 | 无此系统入口 | 生效并保留至重启，应用内选中简体中文 |
| 清除系统应用语言，系统首选 `es`、次选 `zh-CN` | 无此系统入口 | 立即回到 English，冷启动结果一致 |
| 发生上述变化后进入新 `:session` | 与主进程语言一致 | 与主进程语言一致 |

## 2. 资源与接入

默认英文放在 [values/](../../../app-android/src/main/res/values)，简体中文放在 [values-b+zh+Hans/](../../../app-android/src/main/res/values-b+zh+Hans)。同一变更补齐所有产品语言的可翻译资源。按下表选择 `strings_<模块>.xml`，先查已有键。

| 文案归属 | 模块 |
| --- | --- |
| 顶栏、共享动作、离线门禁与通用无障碍描述 | `common` |
| 语言菜单、设置与关于、用前须知、安全说明与使用条款及隐私政策 | `language`、`settings`、`help` |
| 钱包工作台与详情、账户导出、地址与多签配置 | `wallet`、`account` |
| 卡片识别与信任、开卡与恢复、记录与凭据管理、共用错误 | `card_access`、`card_init`、`card_manage`、`card_errors` |
| 扫码与播放、交易拒绝、审核与警告、签名与回传 | `scan`、`transaction`、`review`、`signing` |

### 编写资源

- 新键按 `<模块>_<场景>_<含义>` 命名。语义相同才共享，当前译文相同但动作不同的词分开建键。整句、组合提示、分隔符和有意义的无障碍描述放入资源，纯装饰图标不读出。
- 动态值使用 `%1$s`、`%2$d` 等编号占位符。译文可调序，保留参数编号、类型与含义，注释说明单位和公开来源。数量用 `plurals`，按语言提供适用类别并保留 `other`。例如 `card_manage_attempts_remaining` 只处理卡片明确报告的剩余次数。
- 品牌、许可原文、词表和协议标识保持原值。地址、路径、金额、费率按既定格式生成后嵌入，必要时仅在展示层隔离双向文本，不改变复制或导出的字节。默认名称仅在新建时本地化并检查重名，已保存名称原样读取。
- 助记词、词序号、PIN、PUK、密码短语和种子不得进入翻译参数或无障碍描述。专用展示及可公开的掩码状态按 [02 第 4 节](../02-threat-model.md#4-秘密处理与生命周期)处理。私有文案不得上传外部翻译服务。

### 接入代码

- Compose 使用 `stringResource` 等资源接口。非 Compose 状态与回调传递 [UiMessage.Text 或 Plural](../../../app-android/src/main/java/org/oms/signer/i18n/UiMessage.kt)，只传审核可公开的 `PublicText`、`PublicInt`、`PublicLong`。显示时用当前 Activity 或 `LocalContext.current` 调用 `UiMessages.resolve(context, message)`。持久化、跨进程协议和业务判断使用稳定标识，不能依赖译文或资源 ID。
- 卡片、扫码和交易共用 [CardText](../../../app-android/src/main/java/org/oms/signer/i18n/CardText.kt)。各进程在 Activity 创建时绑定本地化资源，不缓存 Activity。多签配置与扫码失败分别经 [ScanFailure.Policy 和 ScanFailure.Scanner](../../../app-android/src/main/java/org/oms/signer/session/HostState.kt) 传递。
- 卡片错误在 [CardErrors.kt](../../../app-android/src/main/java/org/oms/signer/session/CardErrors.kt) 按错误和卡型匹配标题、正文与动作。
- 交易拒绝和签名失败查 [TransactionMessages.kt](../../../app-android/src/main/java/org/oms/signer/session/TransactionMessages.kt)，审核警告查 [ReviewScreen.kt](../../../app-android/src/main/java/org/oms/signer/ui/transaction/ReviewScreen.kt)。优先按 core 代码映射。仅从已知格式提取公开参数，区分输入、输出、地址及签名项编号。匹配常量标记 `translatable="false"`。未知错误用本地化提示，不回显原始诊断或扫码内容。引擎诊断变更时同步复核映射和公开夹具。

## 3. 术语与安全语义

表中维护跨模块用词，完整句子以 XML 为准。新增概念先查同类资源；改动术语时同步检索标题、正文、操作、无障碍描述与文案断言，逐种语言复核。测试定位使用稳定语义标识，另行断言可见译文。

普通功能列表的副标题用简短短语，同组统一省略句末句号。中文优先通过精简措辞减少孤字，保留适用条件与操作对象，避免用硬换行适配单一宽度。多签配置的导入、核对和保存入口用 multisig configuration，签名策略用 multisig policy。英文取消状态用 canceled，系统开关名用 Airplane mode。

| 简体中文 | English | 使用边界 |
| --- | --- | --- |
| 我的钱包／我的卡片 | My wallets / My cards | 钱包档案用 wallet profile，操作卡片时指明目标卡 |
| 密码保护／PIN／PUK | App lock / PIN / PUK | 区分系统认证、卡片 PIN 和解锁凭据 |
| 助记词／密码短语／种子 | recovery phrase / passphrase / seed | 单个词用 word，备份用 recovery phrase backup，BIP39 密码短语不同于 PIN |
| 钱包指纹 | Wallet fingerprint | 账户核对页使用此标签，与卡片硬件公钥、系统指纹认证区分 |
| 单签／多签 | Single-signature / Multisignature | 账户类型用完整名称，门限摘要可用 multisig，保留门限与参与者总数 |
| 找零／手续费／费率 | change / fee / fee rate | 保留核验状态与 sat/vB 单位 |
| 签名／签名交易 | signature / Sign transaction | 区分签名结果与发起操作 |

**安全文案复核**。逐个分支比较各语言的主体、状态、风险和允许的下一步。译文不能扩大操作权限或提高结论的确定性。

- **交易**。区分申报费用与已核验费用，保留未核验原因及勿重复签名提醒。无法证明的找零按付款展示，有限验证时提示逐项核对所有输出。本机已验签进度、多签门限和广播状态分别描述。
- **凭据**。已知次数按实际数量显示，未知次数与已锁定各用独立文案。只在允许时提示 PUK 解锁。区分只读核查与主动验证一次新 PIN，见[卡片公共接口](../protocols/card-interface.md#4-跨卡族-pin-修改与-keycard-puk-解锁)。
- **写卡与重置**。重置前说清不可撤销、清除范围、受影响钱包和备份要求。结果未知时说明卡片可能已改变，保留备份并贴回同一张卡只读核查，不引导直接重试。

### 使用条款与隐私政策

仓库公开英文文本见[使用条款](../../../TERMS.md)和[隐私政策](../../../PRIVACY.md)。修改任一政策时，逐节对照各语言 `strings_help.xml` 的 `help_terms_*` 与 `help_privacy_*`，同步核对设置入口和用前须知。允许调整分段和排版，须保持适用范围、风险、责任和数据处理含义一致。

权限、数据保存或删除行为变化时复核隐私政策。使用限制、责任或审计披露变化时复核使用条款。检查脚本只能确认资源与链接存在，语义和离线阅读体验按[页面语言走查](testing/android-device-testing.md#页面语言走查)人工核对。

## 4. 新增语言

1. **定义匹配规则**。确定语言自称、BCP 47 标签、脚本与地区匹配方式。在 [AppLanguage.kt](../../../app-android/src/main/java/org/oms/signer/i18n/AppLanguage.kt) 注册，检查 `resolveRegisteredLanguageTag` 的匹配顺序及英文回退。业务页面继续使用统一消息接口。
2. **补齐资源**。按 [locale_folder_for_tag](../../../ci/check-localization.py) 选择目录。例如 `zh-Hans` 对应 `values-b+zh+Hans`。从默认英文提取可翻译键，补齐无障碍、系统提示、复数及错误恢复文案，不复制不可翻译常量。
3. **同步打包与检查**。在 [build.gradle.kts](../../../app-android/build.gradle.kts) 的 `localeFilters` 加入资源限定符（如 `b+zh+Hans`）。保留 [resources.properties](../../../app-android/src/main/res/resources.properties) 的默认英文与自动生成的系统语言声明。同步检查脚本的 `EXPECTED_PRODUCT_LOCALES`、`LANGUAGE_SELF_NAMES` 和[正反例](../../../ci/test-localization.py)。仅用于测试的语言不得进入产品包。
4. **验证语言行为**。更新 [LanguageChecks.kt](../../../app-android/src/test/java/org/oms/signer/i18n/LanguageChecks.kt) 的匹配用例与 [ResourceCopyChecks.kt](../../../app-android/src/test/java/org/oms/signer/i18n/ResourceCopyChecks.kt) 的 XML 加载和文案断言。按[界面语言验收](testing/android-device-testing.md#5-界面语言)检查资源、双进程、系统设置与界面，并用 [check-package.py](../../../ci/check-package.py) 核对 APK 语言声明。
5. **同步支持范围**。验收通过并启用时更新本文、[产品规格](../01-product-specification.md#8-设置与帮助)和[验收证据](testing/evidence.md#兼容性与验证范围)。
