# UI 规则基线（全量自查对照表）

规则库：ehmo/platform-design-skills 的 Android 分册
（`skills/android/SKILL.md`，编号规则 R1–R10，MIT）——Compose 专用、
规则带编号可逐条核对。项目自有规则作为覆盖层（用户设计理念），冲突时
以项目规则为准并记录在案。

## 已采用（规则库）

- R1.1/R1.2：动态色默认 + 静态兜底；组件禁止硬编码色值，只引色角色
  或主题令牌。状态色集中为 `ui/theme/Color.kt` 的 Status* 令牌。
- R1.4：前景必须配对 on 色角色（容器色与内容色成对使用）。
- R1.7/R1.8：亮/暗双主题；暗色用 surfaceContainer 阶梯。
- R1.9：外观三段（跟随系统/浅色/深色）由 `ThemePrefs` 持久化并即时生效；
  Material You 关闭时回到高对比基线色板（文字角色在卡片色上 ≥ 7:1）；
  AMOLED 纯黑只在深色生效，背景与最低一档容器为纯黑，其余容器档位向黑压缩。
- R3.5：紧凑宽度页面边距统一 16dp；网格间隙 8dp。
- R4.1：字号只用 `sp` 且只走 Typography 角色；需要等宽时对角色
  `.copy(fontFamily = Monospace)`，不写 `fontSize =` 字面量。
- R5.5：小 TopAppBar 为主；R5.7 操作图标 ≤3 个，超出进浮层。
- R5.17/R5.18：二值/多选切换用 FilterChip，横向流式排列不竖堆。
- R6.1：交互元素必须有 contentDescription（图标按钮全覆盖）。
- R6.5/R6.6：触控目标 ≥48dp；视觉小于 48dp 时用
  minimumInteractiveComponentSize 扩触控区而不是放大视觉。
- 形状：卡片、搜索框、弹窗及弹窗输入框统一使用连续大圆角
  `shapes.extraLarge`（24dp），徽标/标签 `shapes.small`；禁止在组件里写裸
  RoundedCornerShape(数值.dp)。

## 项目覆盖层（优先于规则库）

- 零文案：界面不写说明句，信息只用图标 + 数字 + 控件表达。
- 图标优先：动作先给图标，文字是补充不是主角。
- 不用分隔符拼文本，不使用圆点分隔字符串。
- 状态红绿灯语义恒定：就绪绿 / 启动中橙 / 失败红，不随壁纸动态色变。
- 日志页是终端画布：深底 + 硬编码行色是刻意保留的终端观感，
  不适用 R1.2，但字号仍须走 Typography 角色。
- 列表选择态统一：中性 surfaceContainer 填充 + 1.5dp primary 描边，
  不以大面积高饱和填充表示启用或选中状态。
- 拖拽柄使用固定 48dp 触控区域，不拉伸卡片高度，也不添加背景色块。
- 页面转场只用水平滑动：新页面自右滑入，旧页面向左退三分之一宽度，返回反向；
  不做缩放也不叠淡入淡出；预测性返回（Android 14+）沿用同一组滑动。
- 三段式选择用 `LumineSegmentedControl`：`surfaceContainerHigh` 轨道，选中段为
  中性 `surfaceContainer` 填充加 1.5dp primary 描边。
- 高级参数默认折叠在底部卡片（`CollapsibleSection`），展开用平滑的纵向动画。
- 不起作用的字段保持可见但置灰且不可点：出口为阻断时 DNS/分片/TLS/超时/重试/缓存
  置灰；未启用分片（RAW、TTL-D 等）时记录数、分段数、OOB、发送间隔置灰；出口为
  WARP 时钉住与映射置灰并标注 WARP 忽略自定义映射。

## 已知偏离（记录在案，不在本轮处理）

- R5.6 AppBar 滚动折叠：当前静态小栏（页面短，折叠收益低），不接入。
- R3.1/R3.3 窗口尺寸类自适应：手机单形态，列表双列已覆盖主要场景。
