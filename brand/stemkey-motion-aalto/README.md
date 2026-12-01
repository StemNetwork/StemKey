# StemKey 按钮和导航动效

2026-11-30 · Aalto

## 选型

| 部分 | Android | Chromium |
| --- | --- | --- |
| 按钮组件 | 现行 Compose BOM `2026.03.00` 提供的 Material 3 `1.4.0`。接入 Filled、Filled Tonal、Text、Icon 和 Filter Chip。删除操作使用红色的 Filled。 | Web Awesome `3.15.0` 原生按钮样式。抽取 MIT 许可的按钮部分，映射到 StemKey 色彩和尺寸。继续使用 HTML `<button>` 的原生键盘、表单提交和禁用语义。 |
| 按压反馈 | AndroidX Material 3 自带的 Ripple。按钮文字和图标的位置固定。 | Google Material Web `2.5.0` 的 `md-ripple`。扩散限制在按钮内，使用按钮文字前景色和 12% 不透明度。组件随扩展打包。 |
| Tab | Compose Animation。选中时立即切换图标和语义，2 dp 短线在当前项内展开。 | CSS transition。同一批导航节点保留键盘焦点。宽屏用竖线，窄屏用短横线。 |
| 页面 | Compose `Animatable`。只移动当前内容层。 | 浏览器 Web Animations API。切页立即替换 DOM，短动画跟随新内容。 |

按钮比较了 Material 3、Web Awesome 和 Radix。Material 3 已经是 Android 应用依赖。Web Awesome 的原生样式允许扩展保留现有表单结构。Radix 的 React 基础组件适合已有 React 的产品。动效比较了 Material Ripple 式的按点反馈、整钮缩放和图案位移。按点反馈保留文字和触控位置，在审批或付款操作上也能和实际完成状态区分开。

过场比较了 CSS/WAAPI、Motion `animateView` 和浏览器 View Transition。StemKey 的内容更新频繁，采用当前内容的短入场，把上一屏退出和状态刷新交给原有渲染流程。Carbon 的参考价值是日常动效与品牌展示各有节奏。

[Material 3 按钮](https://developer.android.com/develop/ui/compose/components/button) · [Web Awesome 源码](https://github.com/shoelace-style/webawesome) · [Material Ripple 源码](https://github.com/material-components/material-web/blob/main/docs/components/ripple.md) · [Radix](https://www.radix-ui.com/primitives) · [Motion](https://motion.dev/docs/animate-view) · [Chrome 过场](https://developer.chrome.com/docs/modern-web-guidance/guides/ui-behaviors/directional-navigation-transitions) · [Carbon motion](https://github.com/carbon-design-system/carbon/tree/main/packages/motion)

## 表现

- 按钮保留矿蓝深浅主题。主要和次要动作分别使用深浅两档实色。文字、图标动作采用透明底。8 dp 或 CSS px 圆角，至少 48 dp 或 CSS px 的触控目标。英文可换行，Android 的并排按钮空间不足时堆叠。键盘焦点用短线显示。按钮上的旧水印已撤除。Chromium 保留 Material Ripple 上游的 450 ms 扩散，原生按钮色过渡为 120 ms。
- Tab 短线展开 150 ms，退场 100 ms。当前项标签、Phosphor 图标和选中语义立即到位。按压可以转成取消，按钮动效的结束时机独立于提交结果。
- 主页面 180 ms、详情 200 ms。内容从 6 或 8 dp/CSS px 和 90% 不透明度归位。宽屏交易列表固定，详情独立入场。快速切换直接启动最新页面。交易签名、锁屏、收据结果走原有即时路径。
- Android 读取系统动画时长设置，Chromium 响应 `prefers-reduced-motion`。减少动效时，保留清楚的按下色、选中标记与焦点，关闭 Ripple 扩散和过场。

## 源码和许可

- Android 的 [WalletButtons.kt](../../wallet/android/app/src/main/java/org/stem/wallet/WalletButtons.kt) 和 [WalletMotion.kt](../../wallet/android/app/src/main/java/org/stem/wallet/WalletMotion.kt) 是应用接入点。
- Chromium 的 [button-base.css](../../wallet/browser/button-base.css)、[app.css](../../wallet/browser/app.css) 和 [wallet-motion.js](../../wallet/browser/wallet-motion.js) 是扩展接入点。Web Awesome 的 [MIT 许可](../../wallet/browser/LICENSE.webawesome.md) 随包分发，Material Ripple 的 Apache 2.0 许可及传递依赖声明进入构建生成的 `THIRD-PARTY-NOTICES.txt`。

## 已验证

- Android API 36 模拟器的资产、收款和交易详情四项界面测试通过。横竖屏交易详情在关闭系统动画后复测通过。72 项 JVM 测试通过。
- Chromium 扩展实测按压、拖出取消、Enter 操作、焦点保留、连续切页、偏好切换和 390 CSS px 布局。离线创建、恢复和消息证明流程通过。
