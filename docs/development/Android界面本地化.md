# Android 界面本地化

> **读者**：编写、翻译或审查 Android 界面文案和资源的协作者与 Agent。

界面布局与字号适配见 [UI 设计规范](../design/UI设计规范.md#10-多语言与屏幕适配)。语言选择、回退与双进程行为以[接口与规范](../04-接口与规范.md#21-android-界面语言)为准。

## 术语

| 简体中文 | English | 使用约定 |
| --- | --- | --- |
| 钱包／我的钱包 | wallet / My wallets | 钱包档案用 wallet profile |
| 卡片／我的卡片 | card / My cards | 安全操作指明当前是哪张硬件卡 |
| 密码保护 | Password protection | 指设备锁屏凭据保护本地档案 |
| PIN | PIN | 分清卡片 PIN 与系统锁屏凭据 |
| PUK | PUK | 解锁卡片流程可写 PUK 解锁 / Unlock with PUK |
| 密码短语 | passphrase | 指 BIP39 可选密码短语 |
| 助记词 | recovery phrase | 逐词操作用 word，备份用 recovery phrase backup |
| 种子 | seed | 指派生或写入卡片的种子材料 |
| 主指纹 | master fingerprint | 普通指纹用 fingerprint，注意主体与上下文 |
| 找零 | change | 仅用于已证明归属的找零 |
| 费率 | fee rate | 保留 sat/vB |
| 单签／多签 | singlesig / multisig | 保留原门限和参与者数量 |
| 签名／签名交易 | signature / Sign transaction | 状态说明区分本机已验签进度与多签门限 |

## 安全文案

| 状态 | 简体中文 | English | 必须保留的含义 |
| --- | --- | --- | --- |
| 费用未核验 | 费用未核验 | Fee not verified | 明确核验状态，保留既有缺前序交易原因与可用操作 |
| 找零归属无法证明 | 无法证明为找零，按付款展示。 | Change could not be verified. Shown as a payment. | 保留对外付款展示规则 |
| 写入结果未知 | 写入结果未知，卡片可能已被修改。请保留助记词备份，重新贴回同一张卡只读核对状态。 | The write result is unknown. The card may have changed. Keep your recovery phrase backup and tap the same card again to check its status without writing to it. | 按流程替换动作主体（写入／重置），只读核对先于任何重试 |
| 不可逆重置 | 重置卡片无法撤销。继续前请确认你有可用的助记词备份。 | Resetting the card cannot be undone. Confirm you have a usable recovery phrase backup before continuing. | 保留具体清除范围、确认门禁和受影响钱包 |
| 剩余一次 | 还可尝试 1 次 | 1 attempt remaining | 单数 |
| 剩余多次 | 还可尝试 %1$d 次 | %1$d attempts remaining | 保留卡片提供的确切计数 |
| 已锁定 | PIN 已锁定 | PIN is locked | 锁定另用状态文案，按卡型展示可用恢复入口 |
| 次数未知 | 剩余尝试次数未知 | Remaining attempts unknown | 只有确切计数才显示数字 |
| PUK 恢复 | 使用此卡的 PUK 解锁 PIN。 | Use this card’s PUK to unlock its PIN. | 仅在当前流程允许 PUK 解锁时展示 |
| 中断后核对 | 请重新贴回同一张卡，按提示核对操作结果。 | Tap the same card again and follow the instructions to verify the result. | 保留只读核对或按规范单次验证新 PIN 的区别，分开呈现后续动作 |

每个分支只显示规范允许的恢复动作。PIN 修改、PUK 解锁和提交中断以 [04 第 5.3 节](../04-接口与规范.md#53-跨卡族-pin-修改与-keycard-puk-解锁)为准。安全提示的两套文案须覆盖同一主体、状态、风险、剩余次数和操作限制。

## 资源与展示

- 按职责拆分 `strings_<module>.xml`，使用 `<module>_<screen>_<meaning>` 形式的 snake_case 键。默认英文放在 `res/values`，简中镜像放在 `res/values-b+zh+Hans`。共享动作在公共模块定义一次，语义不同的同形词分别建键。无障碍描述使用有意义的资源键，纯装饰图标沿用空描述。
- 完整句子、分隔符、组合提示和无障碍描述通过资源表达。动态值用有编号且类型一致的占位符，例如 `%1$s`、`%2$d`。译文可调序，参数含义、序号和类型固定。注释标明参数单位及公开数据来源。数量用 `plurals`，各语言按自身规则提供数量类别，必须有 `other`。锁定、未知与普通数量是独立语义。控制测试定位使用稳定语义标识，另按语言断言可见文案。
- 用当前界面 locale 的资源上下文解析。非 Compose 层传递稳定语义消息和允许公开的参数，界面或系统提示实际显示时解析。协议常量、持久化键和状态判断使用稳定标识。技术字段、既定金额与费率格式先按现有规则产生，再作为公开字符串嵌入。原文显示的品牌、许可和词表沿用原数据。用户命名及已保存名称直接显示，新建默认名称使用当前语言并继续做同名检查，保存后成为普通名称。
- 布局使用 start/end，技术数据保持其阅读方向，必要时在展示层隔离双向文本并保留所复制或导出的原值。长句可换行，窄屏和大字号下应能完整阅读并操作。
- 秘密值禁止进入翻译参数，包括助记词、词序号、PIN、PUK、密码短语和种子。原有专用秘密显示路径及清理规则沿用[安全模型](../02-威胁模型与安全边界.md)。仅可使用现行无障碍合同已允许公开的状态，例如掩码控件的长度。

## Android 接入

正式构建离线内置 English 与简体中文资源。Android Gradle 插件根据限定的 `localeFilters` 和 `resources.properties` 中的默认语言生成系统应用语言声明，避免依赖库的其他语言进入声明。检查命令与设备用例见[Android 设备验收：界面语言](testing/Android设备验收.md#5-界面语言)。

[AppLanguage.kt](../../app-android/src/main/java/org/oms/signer/i18n/AppLanguage.kt) 集中维护标签、自称、脚本映射与读写。主入口和继承该入口的会话 Activity 在 `attachBaseContext` 使用单语言配置。API 26–32 由主进程在 `noBackupFilesDir/app-language` 原子替换显式标签，每个进程启动时重新读取。API 33+ 通过 `LocaleManager` 读取系统首选和显式选择，只有手选时写入应用语言。语言变更沿用 Activity 重建、失焦和会话终结规则。

- Compose 直接调用 `stringResource(R.string.settings_language_title)`。非 Compose 层用 [UiMessage](../../app-android/src/main/java/org/oms/signer/i18n/UiMessage.kt) 保留消息标识，显示时调用 `UiMessages.resolve(context, message)`。传入当前 Activity 或 `LocalContext.current`，避免应用上下文的系统次选回退。
- 参数以 `UiMessageArgument.PublicText`、`PublicInt`、`PublicLong` 显式标记。调用方先审核数据能否公开。资源 ID 仅供当前构建内解析，持久化及跨进程协议继续使用稳定业务标识。
- 语言菜单用 `strings_language.xml`。公共组件、设置帮助、钱包和账户分别使用 common、settings、help、wallet、account 模块；卡片与共用错误使用 card、card_error；扫码与二维码、交易拒绝、审核及签名使用 scan、transaction、review、signing。通用无障碍描述放在 a11y，特定页面描述随所属模块维护。

例如，若审核页资源 `review_inputs_count` 使用 `%1$d` 展示公开输入数量，调用方式如下。

```kotlin
val title = UiMessage.Text(R.string.settings_language_title)
val inputs = UiMessage.Plural(
    R.plurals.review_inputs_count,
    inputCount,
    listOf(UiMessageArgument.PublicInt(inputCount)),
)
```

### 共享组件与钱包

- 顶栏、通用操作、离线门禁、会话交接提示与无障碍描述共用 `strings_common.xml`。设置和关于用 `strings_settings.xml`，首次须知与设置中的安全说明复用 `strings_help.xml`。钱包工作台与详情用 `strings_wallet.xml`，账户、地址核验、公开配置与导出用 `strings_account.xml`。
- Compose 调用方用 `stringResource` 解析标题、按钮、提示及描述。`Primary`、`Quiet`、`Ghost`、`ListRow` 接收独立的 `tag`。控件标识不包含钱包名称、账户数据或译文。测试使用 `UiActions.clickTag(tag, expected)` 定位并核对文案。
- 顶栏 `barTitle` 与钱包档案服务通过当前 Activity 提供的资源解析函数获取文案。多签配置错误用 `ScanFailure.Policy` 传递资源标识，扫码器的消息由 `ScanFailure.Scanner` 承接。卡片、扫码与交易页面接入时复用这些入口。只有新建档案时生成默认名称，重开档案直接读取原名称。

### 卡片与凭据

- 识别、信任及会话提示用 `strings_card_access.xml`，开卡与恢复用 `strings_card_init.xml`，卡片记录、凭据和重置用 `strings_card_manage.xml`。卡片与交易共享的 `HostError` 由 `CardErrors.kt` 统一映射到 `strings_card_errors.xml`。调用方传入错误及实际卡型，通过 `hostErrorTitle`、`hostErrorMessage` 和 `cardErrorAction` 显示，动作按 `CardErrorActionKind` 分派。
- 主进程和会话进程分别在 Activity 创建时绑定当前语言的 Android 资源。`CardText` 使用 `UiMessages` 解析公开文案，不保存 Activity。JVM 用例通过 `installCardLanguage` 注入同一套 XML。可传公开卡片名称、版本、键盘按键标签、已允许公开的长度或位置等，禁止传用户输入值。已知尝试次数使用数量资源，未报告次数、已锁定和写入结果未知各自独立处理。
- 英文按比特币钱包习惯表达。用 `Back up recovery phrase` 提醒备份，`Restore wallet` 表示恢复已有钱包，`Tap the same card` 强调必须使用同一张卡。写入中断须明确是否已发出命令、哪些信息仍待核对和允许执行的下一步。用中文原文逐项撰写、复核，私有文案不得上传外部翻译服务。

### 扫码、交易与签名

- 扫码器和二维码播放进度使用 `strings_scan.xml`。跨网络、配置类型不符和交易拒绝使用 `strings_transaction.xml`。审核、地址逐字符核对及风险提示使用 `strings_review.xml`。签名、续签及签后二维码使用 `strings_signing.xml`。四组共用进程内的 `CardText` 和 JVM 资源加载器。
- 交易拒绝和审核警告优先按 core 的代码选文案。现有 FFI 仅在消息中提供部分位置、阈值、扫码和签名失败详情。只按已知格式读取展示参数，保留输入或输出序号、地址索引及签名项编号各自的含义。原始匹配常量标记为 `translatable="false"`，不交给译者。不认识的错误显示本地化失败提示，不把原始诊断或扫码内容插入界面。引擎消息变化时同步检查映射与公开夹具。
- 找零、金额和手续费核验、警告、签名进度与多签门限均取自审核或签名结果。区分观察钱包申报的手续费和已核验手续费，保留拒绝重复签名的提醒。未导入多签配置时提示逐项核对所有输出。签名进度仅指本次会话内已验签的结果，导出 PSBT 不代表交易已广播。

## 新增语言

1. 确定语言自称、BCP 47 标签、脚本和地区匹配规则。通过语言注册表及 `localeFilters` 注册，并同步资源检查中的产品注册集与适用的语言自称；等翻译及验收齐备后随包启用。系统声明由构建工具生成，业务分支继续使用同一消息接口。
2. 从完整默认英文资源复制各模块键到对应 locale 资源目录。逐项翻译，包括无障碍、系统提示和错误恢复，复核术语、数字类别、占位符、技术数据和方向。与已有语言使用相同的消息语义。
3. 运行资源键、参数、复数和硬编码检查，再运行语言选择及受影响组件的定向用例。校验首选及次选回退、重启、两个进程、适用的系统语言设置和清除。用公开数据核对窄屏、大字号、关键警告与操作。按[验收范围](测试与验收.md#验收范围规则)记录平台、语言组合和结果。
4. 通过验收并启用后，再更新[产品规格中的语言设置](../01-产品规格.md#8-设置与帮助)及[当前状态与待办](../06-当前状态与待办.md)中的实际支持范围。
