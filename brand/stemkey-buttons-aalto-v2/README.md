# StemKey 按钮 · 水印版

主按钮使用现有 Stem 流体图形作为可辨认的水印。次按钮用低饱和底色和 44 dp 可见高度，让同排主次关系更轻。实底危险确认、文字操作和行内图标保持各自的表面层级。[深浅校样](buttons-preview.png) · [动效 GIF](buttons-motion.gif) · [可直接使用的 token](button-tokens.json)

## 水印

使用 [64 × 64 水印 SVG](button-watermark.svg) 作为 alpha 模板，按主题着色。画布为 44 × 44 dp，垂直居中，末端距 8 dp。按钮宽度至少 128 dp 且完整标签能在首端 14 dp、末端预留 60 dp 的内容区单行容纳时，显示水印。布局不足时使用居中纯色按钮。位置根据内容与宽度决定，按压与禁用切换时保持标签位置一致。

| 状态 | 浅色透明度 | 深色透明度 | 水印位移 |
| --- | ---: | ---: | --- |
| 默认与键盘焦点 | 25% | 24.5% | 0 dp |
| 悬停 | 30% | 29% | 0 dp |
| 按下 | 39% | 36% | 向内 5 dp |
| 禁用 | 0% | 0% | 0 dp |

前景色分别为 `#DDE9FF` 与 `#10233E`。水印在标签后方的独立留白区，裁切到按钮形状。按下 **100 ms**，`cubic-bezier(.2,0,.4,1)`。释放或取消 **180 ms**，`cubic-bezier(.16,1,.3,1)`。动画只改变底色、水印位置和透明度，文字与点按区域静止。视觉反馈跟随输入，操作在有效激活时提交。减少动效时位移归零、状态即时切换。动图循环用来演示一次按压，产品按真实输入驱动。[Compose 动效缩放](https://developer.android.com/reference/kotlin/androidx/compose/ui/MotionDurationScale)

## 主次和焦点

- `outline` 迁移为 `secondary`。次按钮的描边宽为 0 dp，默认浅色 `#E8EFF9`、深色 `#1E2D40`，状态颜色见 token。示例为收款、复制付款链接。
- 键盘焦点用按钮下方 2 dp 高的短线，离按钮底部 2 dp。长度取可见面宽的 64%，限 24–64 dp。焦点持续可见，并可和按下同存。强制色模式使用系统焦点标记。[WCAG 键盘焦点](https://www.w3.org/WAI/WCAG22/Understanding/focus-visible.html)
- 各按钮目标至少 48 × 48 dp。窄组先按标签测量，放不下改为纵排。按语义保留完整动作名，Compose 用同一个 `InteractionSource`，Chromium 用原生按钮、`focus-visible` 和系统减少动效偏好。

两种主题启用态文字或图标最低对比度分别为 **6.29∶1**、**6.12∶1**，焦点为 **5.22∶1**、**7.31∶1**。默认水印与底色为 **1.79∶1**、**1.57∶1**，用于品牌装饰。Chromium 校样已实测文字不与水印相交、拖离取消、空格键、窄标签回退及减少动效。[WCAG 文字对比](https://www.w3.org/WAI/WCAG22/Understanding/contrast-minimum.html) · [WCAG 非文字对比](https://www.w3.org/WAI/WCAG22/Understanding/non-text-contrast.html)
