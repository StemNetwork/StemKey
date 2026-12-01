# StemKey 图标系统

Android 使用 **Phosphor 2.1.1 Regular**。主导航通过主题强调色、2 dp 选中线和选中语义表示当前页面。Stem 和 CKB 的品牌图形用于链标与品牌入口。按钮图形随当前按钮组件的文字前景色着色。

[Android 逐屏映射](android-screen-map.json) 索引了 62 条 Compose 路由，另含锁屏、账户和收款人选择器、付款核对、扫码和余额详情等独立界面。32 个使用场景合计 239 条放置记录，并给出对应 Kotlin 源码位置、canonical ID、drawable 名称、尺寸和需要保持文字的控件。映射应按屏幕条件复用，所有现有标签继续使用 Android 字符串资源。

[图标注册表](icons.json) 包含 119 项语义、简中和英文名称、83 个原始 SVG 的固定来源与 SHA-256。[Android VectorDrawable](android/res/drawable/) · [原始 SVG](web/) · [深浅小尺寸校样](android-icons-proof.png)

## 接入优先级

| 页面与控件 | Canonical ID | 用法 |
| --- | --- | --- |
| 底栏与侧栏 | `wallet`、`users-three`、`list-bullets`、`squares-four`、`gear-six` | 24 dp。选中时使用强调色和 2 dp 选中线，保留标签、选中语义和真实待审批计数。只读钱包呈现两个可用导航项。 |
| 首页快捷动作 | 转账 `arrow-up-right`、收款 `arrow-down-left`、跨链桥 `arrows-left-right`、管理 Cell `cube` | 收发保持成对，箭头相对当前账户。跨链方向用来源链→目标链和文字写明。Token 与收藏品入口用 `stack`。 |
| 发送、收款与接收码 | 粘贴 `clipboard`、扫码 `scan`、收款人 `address-book`、生成接收码 `qr-code`、复制 `copy`、分享 `share-network` | 地址输入区各放一个粘贴、扫码和收款人入口。真实 QR 本体、链名和金额保留；分享与复制写明对象，已复制由小勾和可播报文字确认。 |
| 交易与状态 | 发出/收到复用收发箭头。待处理 `clock`、已提交 `paper-plane-tilt`、已确认/结算 `check-circle`、已拒绝 `x-circle` | 方向从明确的账本效果读取。净变化为零或无法确定方向时保留文字。每行至多一个前导；时间、数字及状态分别读。spinner 仅用于实际进行中的工作。 |
| 资产搜索与详情 | 搜索 `magnifying-glass`、查看作品 `image-square`、编辑 `pencil-simple`、置顶 `push-pin`、取消置顶 `push-pin-slash` | 真实缩略图保持完整。筛选标签与金额继续独立；连续创建、转移或销毁流程只在需要定位的入口放图形。 |
| 共享、网站与签名流转 | 审批 `tray`、核对 `clipboard-text`、合约请求 `file-code`、邀请 `user-plus`、连接 `link-simple`、文件导入 `file-arrow-up` | 站内审批、导入文件与跨设备接收是不同入口。签名保存失败的重试用 `arrows-clockwise` 和对象明确的文字。最终签名、授权、拒绝和广播保留明确文字。 |
| 钱包与联系人选择 | 新钱包 `plus`、新账户/收款人 `user-plus`、添加只读账户 `eye` | 分组与名称保留文字，“当前账户”和既有单选语义优先。紧凑列表里的编辑、移除和取消继续有文字。 |
| 设置、备份与安全 | 账户 `user-circle`、备份 `archive`、设备 `devices`、生物识别 `fingerprint`、通行密钥 `key`、密码 `password`、锁定 `lock-simple` | 有子页的设置行用 20dp 前导和 16dp 尾标。设置分组标题用文字。加密备份用 `file-lock`，检查备份用 `file-magnifying-glass`。认证、确认删除、恢复或覆盖数据写明动作和结果。 |

### 任务入口和状态

- **收款人输入。** `RecipientActions` 的粘贴、扫码和收款人入口使用同尺寸前导，各配动作文字。
- **收据里程碑。** 等待使用 `clock`，提交未确认使用 `warning`，已提交使用 `paper-plane-tilt`，其余完成步骤使用 `check-circle`。分隔线使用 `outlineVariant`。
- **付款 Cell。** 选择和管理页的刷新使用 `arrows-clockwise`。明细使用独立复制按钮，输入和排除项各有本地化序号。选择行保留复选框，分隔线沿用主题颜色。
- **跨链消息。** Intercell 消息入口使用 `envelope-simple`。审批收件箱使用 `tray`。

## 尺寸、状态与无障碍

- 底栏和侧栏 24dp，行首和独立复制 20dp，按钮前导 18dp，附属方向和尾标 16dp，状态 16–18dp。按钮内图形与文字间距 8dp，每个独立动作至少 48 × 48dp。上游 256 × 256 路径内含线宽，Regular 约为显示在 24dp 时 1.5dp，显示在 20dp 时 1.25dp。 [Android Compose 无障碍](https://developer.android.com/develop/ui/compose/accessibility/api-defaults)
- 普通图标使用 `onSurfaceVariant`（浅 `#41556D`、深 `#BBC9DC`），强调用 `primary`（浅 `#264E94`、深 `#ACC8F7`）。对现有四个背景层，普通图形最低 **6.29:1 / 6.82:1**，强调最低 **6.64:1 / 6.75:1**。按钮图标沿用实际按钮前景色。功能性图标对相邻底色至少 3:1。禁用态保留图形和尺寸，使用父控件的禁用色与禁用语义，当前原因继续用文字交代。 [WCAG 非文字对比](https://www.w3.org/WAI/WCAG22/Understanding/non-text-contrast.html)
- 图形与文字共用点击和焦点。文字已表达语义时，`WalletGlyph` 的 `contentDescription = null`。独立按钮在外层提供对象化标签，例如「复制交易 ID」或 `Copy transaction ID`。复制原始完整值。状态继续使用文本、选中语义或现有通知；单靠颜色或 Fill 变化不足以表达状态。
- 同一操作组统一是否显示前导图标。窄屏和放大字体下允许中英文标签换行，按钮组空间不足时堆叠。设置行继续沿用已有标签和当前值换行逻辑。RTL 镜像层级导航的返回/进入图形，收发箭头由动作语义决定并与文字成对呈现。

## 资源、许可与校样

按 `android-screen-map.json` 中的 `drawable` 接入 `WalletGlyph` 或父组件图标参数。原始路径与 MIT 通知随包保存。Chromium 的 `web.*` 角色也在同一注册表中，SVG 可通过 `currentColor` 或 CSS mask 着色。 [固定版本源包](https://registry.npmjs.org/@phosphor-icons/core/-/core-2.1.1.tgz) · [Phosphor 上游](https://github.com/phosphor-icons/core) · [MIT 通知](LICENSE.phosphor.txt)

[新校样](android-icons-proof.png) 用真实矢量路径在 1× 渲染，重点检查 16、18、24px 的方向、状态和动作差别。页面判断参考了当前 Compose 源码，以及资产、收藏品列表与详情、收藏品转移、合约接收和设置的实机截图。 [以前的双平台校样](icons-preview.png) 保留为历史记录。
