# StemKey Android 对齐计划

以 TondiKey Android `0b17a765f123ababd965a6bb6859004d1bfe8c9e` 的界面、测试和可复现操作为基准。按下表逐条核对工作流，复用 StemKey 已有的入口和双链能力。核对完成后固定这次基准，后续需求单独立项。

## 第一批 · Aalto 审计

- 从资产的待处理交易进入「打开交易动态」，在列表顶部显示原有筛选。「清除筛选」恢复两条链，保留账户范围。用同一账户的两笔跨链待处理凭证复现旧路径并验证恢复。
- 搜索工具栏显示「关闭搜索」，输入框保留清空按钮。清空后继续搜索，关闭后返回资产列表，从详情返回时保留原查询。用同名收藏品和同符号代币验证精确资产身份。
- 共享空间详情、资金入口、新建提案和核对提案使用中英文关键操作。区分保存本地提案、保存导入的提案、批准和广播，核对 360 dp 宽度下的审批规则及按钮。

已通过待处理交易筛选回归、精确资产搜索、创建表单返回原查询，以及 360 dp 下英文、简体中文和繁体中文的共享空间页面测试。审批和广播的链上运行仍归入第二批。

## 第二批 · 功能验收

先运行每组最接近 Tondi 工作流的既有验收。只有发现用户无法完成表内任务或事实展示有误时才补实现，并以同一条验收关闭该项。

七组工作流已完成验收，覆盖模拟器、CKB 与 Stem 本地网，以及 Android 与 Chromium 跨端交换。

钱包验收覆盖独立钱包、命名账户、只读账户和加密恢复预览。系统生成的默认钱包编号随当前语言显示。换密记录随钱包保存，重建界面后会依据实际写入的版本提示使用原密码或新密码，成功解锁后清除提示。账户和付款草稿在换密后可以继续使用，草稿另经三个独立 Android 进程验证恢复和签名后清理。Drive 使用本地 HTTPS 服务验收备份、重试与选定快照恢复，Passkey 使用测试凭据提供方验收 PRF 恢复，指纹验收经过 Android 系统提示和 Keystore。

资产验收覆盖同名和同符号搜索、复制精确 Type、大图、本地封面、置顶和加密备份恢复。手机端从详情返回原行，子目录各自保留查询和滚动位置，宽屏保留列表和详情。Stem 四副本本地网验证了代币发行、增发、销毁、转移，以及收藏品持有人和内容编辑人的独立权限。收藏品编辑草稿加密保存在当前设备，重新打开钱包后恢复。核对使用开始编辑时的链上版本，版本冲突可从编辑页确认丢弃草稿，签名凭证保存后清理对应草稿。

付款验收覆盖金额二维码、精确资产身份、联系人、批量收款人、费用与找零，以及付款草稿的三次独立进程恢复。模拟器验证切换语言后的精确金额，并在签署前拒绝已变更的输入。CKB 和 Stem 本地网确认了 Cell 合并、排除输入、仅用所选输入和最大额付款，并核对持久化凭证。Stem 四副本验证同笔支付含跨链 xUDT、原生代币、收藏品和 CKB 容量，核对了收款与找零 Cell。

活动验收覆盖账户范围、两端同名资产的精确 Type、旧页搜索和按页重试、原交易重发及签名数据恢复。双链本地网验证了 Stem Live Cell 存在与不存在的证明、CKB 区块确认、Stem 认证、CKB 检查点与金库交割，并核对提款凭证和付款凭证之间的对应关系。跨账户转账在活动列表可查看两侧变化并返回原凭证。

共享空间首页已突出当前优先提案，审批收件箱的等待确认项可以直达凭证，已确认的提案留在空间详情。模拟器验证了同屏存在可广播、待确认和等待签名时的入口。CKB 本地网拒绝了未解锁的已签名交易，并在解锁后确认同一笔交易。Stem 四副本本地网验证了多签与时间锁，也确认了金库的代币和收藏品转出。运行入口为 `WalletSharedSpacePresentationTest`、`WalletDevnetTest#sharedSpacesCollectOnChainApprovalsAndEnforceTheUnlock` 和 `WalletDevnetTest#stemVaultCoSignersAndTimeLocksConfirmOnStem`。

CKB 和 Stem 本地网均确认了理事会决议、签名组变更和新规则下的后续决议。Stem 加权治理分别验证了代币和收藏品投票，确认锁定资产按原身份返还、执行结果可查、规则变更可生效。锁定时收到的金库邀请也通过了 Android 解锁、核对、保存测试。

网站验收使用两个 HTTPS 来源。Chromium 与 Android 完成付款和合约签名，验证来源绑定、跨站拒绝、撤销授权和浏览器重开。跨端使用配对和一次性接收码交换精确合约文件及两份独立签名，核对合并结果、收件确认与重开恢复。Android 验证加密备份中的签名结果、重新授权和拒绝改写交易，另经模拟器验收钱包迁移及提案交换。过期接收码由单元测试验证拒绝。

质押验收在 CKB 本地网提交登记、加仓、委托、减持、到期提取、退出和退还质押。这些变更逐笔经 Stem 认证并由 CKB 检查点覆盖。验证者与委托奖励合计 357.5 CKB，经 Android 领取并从 CKB 金库支付。验收同时核对了提前提取和重复领取的拒绝结果。

| 工作流 | 验收条件 | StemKey 验收入口 |
| --- | --- | --- |
| 钱包、账户和恢复 · 已验收 | 独立钱包、命名账户和只读账户可以切换。锁定与解锁入口都能预览恢复内容，覆盖口令、加密文件、Google Drive、Passkey 和生物识别，重启后检查账户与草稿。 | `WalletLibraryFlowTest`、`WalletAccountManagementTest`、`WalletBackupFlowTest`、`WalletDriveBackupTest`、`WalletPasskeyFlowTest`、`WalletBiometricFlowTest`、`WalletPasswordFlowTest`、`WalletPaymentDraftRestartTest` |
| 资产和收藏品 · 已验收 | 可按名称和精确 Type 搜索、查看大图、置顶并恢复。发行、增发、销毁、收藏品移交与可编辑内容更新都验证资产 ID 和对应权限。 | `WalletNativePaymentAssetsTest`、`WalletCappedTokenTest`、`WalletCollectibleTest` |
| 收款、付款和 Cell · 已验收 | 金额二维码与联系人进入常规付款。批量付款、精确输入、最大可付和 Cell 合并，都核对逐项金额、费用和找零，回退恢复原草稿。 | `WalletPaymentQrTest`、`WalletRecipientPickerTest`、`WalletDecimalPaymentTest`、`WalletPaymentDraftRestartTest`、`WalletDevnetTest`、`WalletNativePaymentAssetsTest` |
| 活动、凭证和验证 · 已验收 | 支持单账户与全部账户、资产和交易 ID 查询、旧页加载、失败重试、签名结果恢复、重用收款地址。验收查看提交、确认和结算，核对跨链交易和相同符号的不同 Type。 | `WalletActivityHistoryTest`、`WalletActivityLayoutTest`、`WalletPendingReceiptTest`、`WalletReceiptFilesTest`、`WalletDevnetTest` |
| 金库、理事会与投票 · 已验收 | 待我批准、等待其他签名、等待链上解锁、可广播和已提交凭证。覆盖邀请、规则变更、资产加权投票、提案结果和抵押返还。 | `SpaceProposalWorkTest`、`WalletSharedSpacePresentationTest`、`WalletActivityLayoutTest`、`WalletDevnetTest` |
| 网站连接、请求和跨设备 · 已验收 | 网站发起付款、签名和合约请求，按来源授权、撤销、恢复签名结果。用 Android 和 Chromium 交换真实可核验的文件、二维码与已配对设备消息，验证多签合并和拒绝过期输入。 | `WalletAppInboxTest`、`WalletAppRecoveryTest`、`WalletDeviceTransferTest`、`DeviceTransferTest`、`WalletDevnetTest` |
| 验证者质押 · 已验收 | 查看质押和解锁边界，验证登记、委托、增减质押、退出和奖励。使用当前已提交的链状态核对。 | `WalletDevnetTest`、`tools/wallet_stake_localnet.py` |

Tondi 的 `finiteCodeLeaseReviewExplainsDepositAndAllDeadlineMetrics` 覆盖该协议的代码存储押金和 Note 租期。StemKey 的合约核对展示签名账户的输入、返还容量、费用和签名组。CKB 输入可查看区块高度、周期或时间戳类型的时间锁，DAO 可查看本金、补偿、解锁周期和申领交易的时间锁。Stem 请求按认证区块核对，支持在交易详情中显示请求携带的到期区块。合约签名与广播是独立操作。

## 第三批 · 复核与结束

Android 构建和 97 项 JVM 单测通过，CCC 的 3 项交易测试通过。复拍验收覆盖深浅主题、中英文、360 dp 窄宽度和横屏，核对换行、列表返回与表单状态。截图使用 `font_scale=1.0` 和模拟器默认显示密度，竖屏原图 1080 × 2400，横屏原图 2400 × 1080。主导航的选中态也使用 Phosphor 2.1.1 Regular，并以强调色和短线区分当前页面。

七组工作流、三项审计回归和协议差异记录均已完成，本次对齐结束。
