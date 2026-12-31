# UI 规则基线（全量自查对照表）

规则库：ehmo/platform-design-skills 的 Android 分册
（`skills/android/SKILL.md`，编号规则 R1–R10，MIT）——Compose 专用、
规则带编号可逐条核对。项目自有规则作为覆盖层（用户设计理念），冲突时
以项目规则为准并记录在案。

## 已采用（规则库）

- R1.1/R1.2：动态色默认 + 静态兜底；组件禁止硬编码色值，只引色角色
  或主题令牌。状态色集中为 `ui/theme/Color.kt` 的 Status* 令牌。
- R1.4：前景必须配对 on 色角色（容器色与内容色成对使用）。
- R1.7/R1.8：亮/暗双主题跟随系统；暗色用 surfaceContainer 阶梯。
- R3.5：紧凑宽度页面边距统一 16dp；网格间隙 8dp。
- R4.1：字号只用 `sp` 且只走 Typography 角色；需要等宽时对角色
  `.copy(fontFamily = Monospace)`，不写 `fontSize =` 字面量。
- R5.5：小 TopAppBar 为主；R5.7 操作图标 ≤3 个，超出进浮层。
- R5.17/R5.18：二值/多选切换用 FilterChip，横向流式排列不竖堆。
- R6.1：交互元素必须有 contentDescription（图标按钮全覆盖）。
- R6.5/R6.6：触控目标 ≥48dp；视觉小于 48dp 时用
  minimumInteractiveComponentSize 扩触控区而不是放大视觉。
- 形状：卡片统一 `shapes.extraLarge`（28dp），徽标/标签 `shapes.small`，
  输入框 `shapes.large`；禁止在组件里写裸 RoundedCornerShape(数值.dp)。

## 项目覆盖层（优先于规则库）

- 零文案：界面不写说明句，信息只用图标 + 数字 + 控件表达。
- 图标优先：动作先给图标，文字是补充不是主角。
- 不用分隔符拼文本（不得出现「A · B · C」式拼接字符串）。
- 状态红绿灯语义恒定：就绪绿 / 启动中橙 / 失败红，不随壁纸动态色变。
- 日志页是终端画布：深底 + 硬编码行色是刻意保留的终端观感，
  不适用 R1.2，但字号仍须走 Typography 角色。
- 列表选择态统一：primaryContainer 填充 + 2dp primary 描边。
- 拖拽柄位窄于 48dp（26dp 竖条）：其高度即触控区，宽度为刻意收窄，
  属 R6.6 授权的视觉小于触控例外，不放大。

## 已知偏离（记录在案，不在本轮处理）

- R5.6 AppBar 滚动折叠：当前静态小栏（页面短，折叠收益低），不接入。
- R1.9 手动主题覆盖（系统/亮/暗三段）：未提供，跟随系统。
- R3.1/R3.3 窗口尺寸类自适应：手机单形态，列表双列已覆盖主要场景。
