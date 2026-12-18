# Android 界面本地化

> **读者**：编写、翻译或审查 Android 界面文案与资源的开发者、译者和 Agent。

改文案从[资源与接入](#1-资源与接入)入手，改变术语时同步核对[术语与安全语义](#2-术语与安全语义)。语言选择、回退与双进程行为见 [04 第 2.1 节](../04-接口与规范.md#21-android-界面语言)，排版与屏幕适配见 [UI 设计规范](../design/UI设计规范.md#10-多语言与屏幕适配)。

## 1. 资源与接入

默认英文放在 [values/](../../app-android/src/main/res/values/)，简体中文放在 [values-b+zh+Hans/](../../app-android/src/main/res/values-b+zh+Hans/)。同一变更补齐所有产品语言的可翻译资源。按下表选择 `strings_<模块>.xml`，先查已有键。

| 文案归属 | 模块 |
| --- | --- |
| 顶栏、共享动作、离线门禁与通用无障碍描述 | `common` |
| 语言菜单、设置与关于、用前须知与安全说明 | `language`、`settings`、`help` |
| 钱包工作台与详情、账户导出、地址与多签配置 | `wallet`、`account` |
| 卡片识别与信任、开卡与恢复、记录与凭据管理、共用错误 | `card_access`、`card_init`、`card_manage`、`card_errors` |
| 扫码与播放、交易拒绝、审核与警告、签名与回传 | `scan`、`transaction`、`review`、`signing` |

### 编写资源

- 新键按 `<模块>_<场景>_<含义>` 命名。语义相同才共享，当前译文相同但动作不同的词分开建键。整句、组合提示、分隔符和有意义的无障碍描述放入资源，纯装饰图标不读出。
- 动态值使用 `%1$s`、`%2$d` 等编号占位符。译文可调序，保留参数编号、类型与含义，注释说明单位和公开来源。数量用 `plurals`，按语言提供适用类别并保留 `other`。例如 `card_manage_attempts_remaining` 只处理卡片明确报告的剩余次数。
- 品牌、许可原文、词表和协议标识保持原值。地址、路径、金额、费率按既定格式生成后嵌入，必要时仅在展示层隔离双向文本，不改变复制或导出的字节。默认名称仅在新建时本地化并检查重名，已保存名称原样读取。
- 助记词、词序号、PIN、PUK、密码短语和种子不得进入翻译参数或无障碍描述。专用展示及可公开的掩码状态按 [02 第 4 节](../02-威胁模型与安全边界.md#4-开卡阶段助记词与-abc-三级生命周期)处理。私有文案不得上传外部翻译服务。

### 接入代码

- Compose 使用 `stringResource` 等资源接口。非 Compose 状态与回调传递 [UiMessage.Text 或 Plural](../../app-android/src/main/java/org/oms/signer/i18n/UiMessage.kt)，只传审核可公开的 `PublicText`、`PublicInt`、`PublicLong`。显示时用当前 Activity 或 `LocalContext.current` 调用 `UiMessages.resolve(context, message)`。持久化、跨进程协议和业务判断使用稳定标识，不能依赖译文或资源 ID。
- 卡片、扫码和交易共用 [CardText](../../app-android/src/main/java/org/oms/signer/i18n/CardText.kt)。各进程在 Activity 创建时绑定本地化资源，不缓存 Activity。多签配置与扫码失败分别经 [ScanFailure.Policy 和 ScanFailure.Scanner](../../app-android/src/main/java/org/oms/signer/session/HostState.kt) 传递。
- 卡片错误在 [CardErrors.kt](../../app-android/src/main/java/org/oms/signer/session/CardErrors.kt) 按错误和卡型匹配标题、正文与动作。
- 交易拒绝和签名失败查 [TransactionMessages.kt](../../app-android/src/main/java/org/oms/signer/session/TransactionMessages.kt)，审核警告查 [ReviewScreen.kt](../../app-android/src/main/java/org/oms/signer/ui/transaction/ReviewScreen.kt)。优先按 core 代码映射。仅从已知格式提取公开参数，区分输入、输出、地址及签名项编号。匹配常量标记 `translatable="false"`。未知错误用本地化提示，不回显原始诊断或扫码内容。引擎诊断变更时同步复核映射和公开夹具。

## 2. 术语与安全语义

表中维护跨模块用词，完整句子以 XML 为准。新增概念先查同类资源；改动术语时同步检索标题、正文、操作、无障碍描述与文案断言，逐种语言复核。测试定位使用稳定语义标识，另行断言可见译文。

| 简体中文 | English | 使用边界 |
| --- | --- | --- |
| 我的钱包／我的卡片 | My wallets / My cards | 钱包档案用 wallet profile，操作卡片时指明目标卡 |
| 密码保护／PIN／PUK | Password protection / PIN / PUK | 区分系统认证、卡片 PIN 和解锁凭据 |
| 助记词／密码短语／种子 | recovery phrase / passphrase / seed | 单个词用 word，备份用 recovery phrase backup，BIP39 密码短语不同于 PIN |
| 钱包指纹 | Wallet fingerprint | 账户核对页使用此标签，与卡片硬件公钥、系统指纹认证区分 |
| 单签／多签 | Single-signature / Multisignature | 账户类型用完整名称，门限摘要可用 multisig，保留门限与参与者总数 |
| 找零／手续费／费率 | change / fee / fee rate | 保留核验状态与 sat/vB 单位 |
| 签名／签名交易 | signature / Sign transaction | 区分签名结果与发起操作 |

**安全文案复核**。逐个分支比较各语言的主体、状态、风险和允许的下一步。译文不能扩大操作权限或提高结论的确定性。

- **交易**。区分申报费用与已核验费用，保留未核验原因及勿重复签名提醒。无法证明的找零按付款展示，有限验证时提示逐项核对所有输出。本机已验签进度、多签门限和广播状态分别描述。
- **凭据**。已知次数按实际数量显示，未知次数与已锁定各用独立文案。只在允许时提示 PUK 解锁。区分只读核查与主动验证一次新 PIN，见 [04 第 5.3 节](../04-接口与规范.md#53-跨卡族-pin-修改与-keycard-puk-解锁)。
- **写卡与重置**。重置前说清不可撤销、清除范围、受影响钱包和备份要求。结果未知时说明卡片可能已改变，保留备份并贴回同一张卡只读核查，不引导直接重试。

## 3. 新增语言

1. **定义匹配规则**。确定语言自称、BCP 47 标签、脚本与地区匹配方式。在 [AppLanguage.kt](../../app-android/src/main/java/org/oms/signer/i18n/AppLanguage.kt) 注册，检查 `resolveRegisteredLanguageTag` 的匹配顺序及英文回退。业务页面继续使用统一消息接口。
2. **补齐资源**。按 [locale_folder_for_tag](../../ci/check-localization.py) 选择目录。例如 `zh-Hans` 对应 `values-b+zh+Hans`。从默认英文提取可翻译键，补齐无障碍、系统提示、复数及错误恢复文案，不复制不可翻译常量。
3. **同步打包与检查**。在 [build.gradle.kts](../../app-android/build.gradle.kts) 的 `localeFilters` 加入资源限定符（如 `b+zh+Hans`）。保留 [resources.properties](../../app-android/src/main/res/resources.properties) 的默认英文与自动生成的系统语言声明。同步检查脚本的 `EXPECTED_PRODUCT_LOCALES`、`LANGUAGE_SELF_NAMES` 和[正反例](../../ci/test-localization.py)。仅用于测试的语言不得进入产品包。
4. **验证语言行为**。更新 [LanguageChecks.kt](../../app-android/src/test/java/org/oms/signer/i18n/LanguageChecks.kt) 的匹配用例与 [ResourceCopyChecks.kt](../../app-android/src/test/java/org/oms/signer/i18n/ResourceCopyChecks.kt) 的 XML 加载和文案断言。按[界面语言验收](testing/Android设备验收.md#5-界面语言)检查资源、双进程、系统设置与界面，并用 [check-package.py](../../ci/check-package.py) 核对 APK 语言声明。
5. **同步支持范围**。验收通过并启用时更新本文、[产品规格](../01-产品规格.md#8-设置与帮助)、[语言契约](../04-接口与规范.md#21-android-界面语言)和[支持范围](../06-当前状态与待办.md#1-当前能力)。
