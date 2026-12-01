# StemKey 按钮规范

Android Compose 与 Chromium 共用同一套尺寸、颜色和时序。[交付 token](button-tokens.json) · [深浅对照](buttons-preview.png) · [纹理 PNG](button-grain.png)

## 五种角色

| 类型 | 放置 | 默认与按下 | 纹理峰值，浅／深 |
| --- | --- | --- | --- |
| `primary` | 一个任务区的主动作，如转账、分享付款链接、保存共享空间 | 矿蓝实底，按下换色，内容下移 1 dp | 5.2%／4.4% |
| `outline` | 同组次动作，如收款、复制付款链接、锁定钱包 | 1 dp 描边与透明底，按下加选中底 | 0 |
| `text` | 就近的编辑、取消与辅助文字操作 | 无描边，按下加选中底 | 0 |
| `destructive` | 危险操作最终确认，如移除已配对设备 | 错误色实底，按下换色，内容下移 1 dp | 3.4%／3.2% |
| `icon` | 地址行尾的复制等紧凑操作 | 20 dp 图形居中，按下加选中底，提供本地化动作名 | 0 |

- **焦点**。2 dp 外环、2 dp 间隔，即时显示。焦点与按下可同时存在。外缘预留 4 dp，按钮彼此至少隔 8 dp。
- **禁用**。即时切换到独立颜色，关闭纹理、动效和激活。按钮宽高保持稳定。
- **纹理**。64 px 透明位图按 32 dp／CSS px 平铺，锚定按钮左上角。图层在底色上、文字下，按圆角裁切。按下减半，焦点沿用当前状态。纹理位置固定。

## 手感与实现

按下 **90 ms**，`cubic-bezier(.2,0,.4,1)`。释放或取消 **150 ms**，`cubic-bezier(.16,1,.3,1)`。支持悬停的指针用 **100 ms**，`cubic-bezier(.2,0,0,1)`。只过渡底色、描边、纹理位图透明度及两种实底按钮的内容位移。按下和释放互相打断时，从当时的画面继续过渡。拖离、滚动或取消清除按下，动作在有效激活时提交。

Compose 用同一 `InteractionSource` 驱动按下与焦点，保留按钮语义和 `onClick`，避免与另一组按压效果叠加。Chromium 用原生 `<button>`、`:focus-visible` 与 `disabled`，键盘和指针共享状态。Compose 尊重系统动效缩放，Chromium 尊重 `prefers-reduced-motion`。减弱动效时，颜色和焦点即时切换，位移归零。[Compose 动效缩放](https://developer.android.com/reference/kotlin/androidx/compose/ui/MotionDurationScale) · [CSS 减少动效](https://www.w3.org/TR/mediaqueries-5/#prefers-reduced-motion)

## 尺寸、语言和字标

- 所有触控区域至少 **48 × 48 dp**，Chromium 校样用 48 × 48 CSS px。实底和描边外观至少高 48 dp，文字和图标可见层可为 40 dp。文字用 14 sp／20 sp、Geist SemiBold，简体中文使用系统 CJK 回退字体。[Android 触控规范](https://developer.android.com/develop/ui/compose/accessibility/api-defaults)
- 并排组先按等宽测两条标签能否单行容纳。任一放不下就整组改为纵排。单个按钮可随标签换行增高，中文按语义断行，英文按词断行，保留动作全文。大字体下继续增高，触控区域随之扩展。
- 中英文统一使用 **StemKey**。顶栏用现有 28 dp 流体 Cell 标志，间隔 8 dp，活字 Geist SemiBold 20／24，`-.015em`。名称整段保留大小写，使用主题正文色。链名在所有界面只显示 **Stem** 和 **CKB**。CKB 沿用现有官方无底符号，浅底原黑、深底原白。

## 最低对比度

下表比较四种相邻表面与所有启用状态，包含纹理黑白极端值。前景指文字或图标。实底同时检查与邻接表面的区分度。[WCAG 文字](https://www.w3.org/WAI/WCAG22/Understanding/contrast-minimum.html) · [WCAG 非文字](https://www.w3.org/WAI/WCAG22/Understanding/non-text-contrast.html)

| 检查项 | 浅色 | 深色 |
| --- | ---: | ---: |
| `primary` 前景 | 7.68∶1 | 7.18∶1 |
| `outline` / `text` 前景 | 6.64∶1 | 6.75∶1 |
| `destructive` 前景 | 6.27∶1 | 7.07∶1 |
| `icon` 前景 | 6.29∶1 | 6.75∶1 |
| `primary` 实底与周边 | 6.31∶1 | 5.38∶1 |
| `destructive` 实底与周边 | 5.15∶1 | 5.30∶1 |
| `outline` 边框 | 3.78∶1 | 3.86∶1 |
| 焦点环 | 5.22∶1 | 7.31∶1 |
| 禁用前景最低 | 4.85∶1 | 5.42∶1 |

已在 Chromium 校样实测四种状态、指针移出取消、键盘焦点、减少动效和 320 宽长标签回退，标签字号加倍后也能纵排。Compose 按上述共享规范接入。
