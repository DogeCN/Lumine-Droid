# 精简配置 A/B 与 arena.ai Cloudflare 拦截排查

本文件配套 [device-verification.md](device-verification.md) 使用，覆盖两件事：

- **实验 A**：真机卡顿（#4/#6 优化后依旧）是否由规则数量 / 规则拆分引起；
- **实验 B**：访问 arena.ai 被 Cloudflare 拦截的根因、修复与真机验证阶梯。

涉及文件：

| 文件 | 用途 |
| --- | --- |
| `docs/config_lean.json` | 精简版配置（7 条规则），导入即用 |
| `android/app/src/main/assets/config_default.json` | 默认配置，已含 arena.ai 修复 |
| `enimul/internal/core/config_lean_arena_test.go` | Go 回归测试（由 CI 执行） |

---

## 背景

### 卡顿与"规则拆分"

#4（规则过滤/排序移出主线程、列表稳定 key）与 #6（配置安全、大配置仪器测试）之后，
真机在用例 5（大规则集的滚动、搜索、编辑、禁用/启用、重启）仍反馈卡顿。

与"拆分"相关的两个事实：

1. **配置侧**：上游基线（`7bb67b4`）的 `domain_policies` 只有 175 个键，其中 51 个是
   合并键（用 `;`、`|`、括号分组，如 `*arena.ai;*character.ai;...`）；
   #1（`bed0179`）把这些合并键全部拆成独立条目，现在是 **612 条域名规则
   （329 精确 + 283 通配）+ 165 条 IP 规则 = 777 条**，IP 侧同样从 6 个合并键拆成 165 条。
2. **UI 侧**：规则页把规则拆成域名 / IP 两个列表分区渲染。

无论"拆分"指哪一种，**精简配置都构成对"规则体积/结构"这个变量的直接对照**：
其余字段与默认配置完全一致，只有规则被削减到 7 条。

### arena.ai 被 Cloudflare Blocked

真机访问 arena.ai 出现 Cloudflare 拦截页（"you have been blocked" 一类）。
根因分析见下文实验 B；默认配置已修复，待真机验证。

---

## 实验 A：卡顿是否由规则引起

### 精简配置说明

`docs/config_lean.json`（约 1.5 KB）：

- **规则**：域名 3 条（`arena.ai`、`*.arena.ai`、DoH 入口 `xwfpeb16ii.cloudflare-gateway.com`）
  + IP 4 条（`10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、`fc00::/7` 直连），
  对照默认 777 条；
- **与默认配置逐字节一致**的字段：`dns`、`ttl_probing`、`default_policy`、
  `log_level`、`socks5_address`、`http_address`、`block_udp_443`
  —— 保证 DNS、分流回退、UDP 443 拦截行为不变，唯一变量是规则；
- 所有字段均为现有模型已知字段（Moshi `failOnUnknown` 可导入，Go `CheckConfig` 可通过），
  已由测试 `TestDocsLeanConfigStaysMinimal` 守护；
- **注意**：内置 GFW 分域列表在 Go 核心里，与配置无关，两套配置下完全相同。
  若精简配置下依旧卡顿，嫌疑应转向内置列表匹配、Compose 列表渲染、日志/网络重置循环、
  DNS 测速等，而不是配置里的规则。

### 步骤

1. **备份**：配置页导出当前配置（JSON），确认备份可用（见 device-verification.md 前置说明）。
2. **导入**：把 `docs/config_lean.json` 传到设备，配置页导入。
   导入生成新配置（`import…`），**不覆盖**现有配置。
3. **切换**：选中导入的精简配置，完全退出应用后重新打开（验证重启后状态）。
4. **操作**：重复用例 5 的动作——规则页滚动、输入搜索、编辑一条规则并重新打开、
   禁用/启用一条规则、重启应用检查状态；同时日常浏览若干页面。
5. **对照**：切回默认配置（777 条）重复同样动作。
6. **记录**：每步的时间、是否卡顿及程度、保存失败提示；保留应用内日志。

### 判读

| 精简配置 | 默认配置 | 结论 / 下一步 |
| --- | --- | --- |
| 不卡顿 | 卡顿 | **规则相关**（体积或拆分结构）。下一步按规则量二分：手工裁出 ~200 条、~400 条两档再测，定位是"绝对数量"还是"某段规则/某种结构"（如通配条目、某族域名）触发。 |
| 卡顿 | 卡顿 | **与配置规则无关**。嫌疑转向：内置 GFW 列表匹配、规则页 Compose 渲染、配置读写/禁用快照 IO、网络重置循环（#6 已做去抖）、DNS 测速（#5）。此时应抓取卡顿时刻的导出日志并考虑 Profile。 |
| 不卡顿 | 不卡顿 | 卡顿未复现，回到 device-verification.md 用例 5 记录环境差异（机型、温度、后台）。 |

---

## 实验 B：arena.ai 被 Cloudflare Blocked

### 回归窗口与 #6（d61f239）审计

用户确认：该问题在 #6 之前**不存在**，是 #6 引入的回归。对 #6 全部 21 个变更
文件逐一审计后，结论是 —— **#6 没有改动任何路由逻辑**：

- Go 侧唯一改动是 `dns.go` 的 DNS 测速（`ProbeDNSUpstream` 改为独立直连探测、
  空响应检查），不触碰正常解析与分流；配置资产未变；核心每次启动都从同一份
  `config.json` 读取（`StartLumine → LoadConfig`），`ensureConfigFile` 只在文件
  缺失时播种。
- 配置 IO 加固（failOnUnknown、AtomicFile、锁、`port` 字段补录）只做"拒绝与
  保全"，不改变文件内容（资产中 `port` 出现 0 次）。
- **#6 的行为变化（均不改路由，已排除为本问题成因）**：
  1. `onTaskRemoved`：#6 前划掉任务会停止核心、移除前台通知；#6 改为保持运行
     —— 但用户确认 #6 前测试时 **VPN 一直开着**，此条不成立；
  2. `ServiceRestartReceiver`：恢复闹钟时钟基准错误（缺陷清单已记录）在 #6 修正；
  3. `NetworkMonitor`：网络事件改为按网络身份跟踪，`ResetRuntimeState`
     （仅重建 DNS/TTL 运行态）触发时机变化 —— 不改变路由。

**触发机制（结合资产与包名历史）：配置在换包/重装时被重新播种**

- 资产时间线：`config_default.json` 直到 **2026-09-05（7601c52）** 才首次加入
  arena 规则（合并键 `*arena.ai;…`，带 `nat64_prefix`）；**2026-12-19（#1）**
  起拆为 `arena.ai` + `*.arena.ai` 两条精确规则，同时把包名从 `com.moi.lumine`
  改为 `com.moi.lumine.custom` —— 改包名即全新应用数据，配置会从**当次安装的
  资产**重新播种（`ensureConfigFile` 只在文件缺失时播种，老应用升级不会重播）。
- matcher 语义（`enimul/internal/addrtrie/domain.go`）：`*arena.ai`（`*` 前缀、
  非 `*.`）会**精确匹配裸域名 `arena.ai`** —— 即 2026-09-05 之后播种的任何配置
  都带**生效的** arena nat64 规则。
- **推断**："之前能访问"的那份配置播种于 **2026-09-05 之前**（资产里没有 arena
  规则 → 命不中 → `plainFallback = raw` 本机直连，VPN 开着也正常）；
  在 #6 时期**首次安装 `.custom` 包**（或安装签名不兼容触发卸载重装/清数据）→
  配置从 #6 资产重新播种 → arena nat64 规则就位 → NAT64 出口 → WAF 拦截。
  **#6 的代码无辜；回归的载体是配置文件内容。**（若曾在 #1–#5 装过 `.custom`
  包，请告知 —— 那将把播种点前移，机制不变。）

**真机核对（一分钟）**：
1. 规则页搜索 `arena`：看到 `arena.ai` 与 `*.arena.ai` 两条独立规则 → 当前配置
   是 #1 后资产播种，与推断一致；搜索无结果或只有一条含 `character.ai` 的合并键
   → 推断不成立，转下方日志判定。
2. 若老应用（`com.moi.lumine`）仍安装，可在其上打开 arena.ai 对照：老配置应无
   arena 规则、应能正常访问 —— 这就是"之前能访问"的活标本。

### 根因（基于配置路径推理；沙箱无法直连 arena.ai 实测）

当前（修复前）访问 arena.ai 的拨号链：

1. `arena.ai` 命中域名规则 `mode: tls-rf` + `nat64_prefix: 2001:67c:2960:6464::`；
2. 解析到 Cloudflare 段（如 `104.18.14.206` ∈ `104.16.0.0/13`），
   `ip_policies` 把全部 Cloudflare 段 `map_to: cdn.rpnet.cc`；
3. `cdn.rpnet.cc` 是 **Cloudflare 优选域名**（CN 社区常用的 CNAME 优选入口，
   参见 DoHflare 文档与 SNIBypassGUI 探测配置），它只是换一个 Cloudflare anycast
   边缘节点——SNI 仍是 `arena.ai`，由 Cloudflare 按 SNI 统一路由到 arena 的站点，
   **这一步不改变源 IP，不是中继，也不是拦截来源**；
4. 真正改变源 IP 的是 **NAT64**：目标被合成到 `2001:67c:2960:6464::/96`，
   连接经 NAT64 网关转发，Cloudflare 看到的客户端 IP 是 **网关出口 IP**
   （共享/机房属性的地址）。arena.ai 的 WAF 对这类 IP 激进拦截 → 返回拦截页。

结论：**拦截来自 NAT64 出口 IP**。修复 = 让 arena.ai 回到设备本机源地址。

### 修复内容（已改）

`config_default.json` 中 `arena.ai` 与 `*.arena.ai`：

```json
"arena.ai":     { "mode": "tls-rf" },
"*.arena.ai":   { "mode": "tls-rf" }
```

- 移除 `nat64_prefix` → 拨号源 IP 恢复为设备本机地址（与不开 VPN 时一致）；
- 保留 `mode: tls-rf`（TLS 记录分片，抗 SNI 重置，不改变源 IP）；
- 保留 Cloudflare 段 → `cdn.rpnet.cc` 的优选重定向（只换边缘节点，对源 IP 无影响）。

Go 回归测试 `config_lean_arena_test.go`：

- `TestConfigDefaultArenaAiRulesStayOffNAT64Egress`：默认配置审计，防止 `nat64_prefix` 回归；
- `TestPlanRequestArenaAiDialsNativeEgress`：行为测试，钉住完整路由决策
  （无 NAT64 合成、保留优选重定向）；
- `TestDocsLeanConfigStaysMinimal`：精简配置可解析且保持极小规则集。

### 真机上如何生效（重要）

默认配置资产只影响**全新安装/首次生成**；已有设备上的 `config.json` 不会自动更新。
三选一：

1. **推荐（与实验 A 合并）**：导入 `docs/config_lean.json`——内含修复后的 arena 规则；
2. **改现有配置**：规则页编辑 `arena.ai` 与 `*.arena.ai`，清空 NAT64 前缀字段
   （#4 已支持编辑该字段）；
3. **改 JSON**：导出当前配置，删除这两条规则里的 `nat64_prefix` 行后重新导入。
   只删字段不会触发"未知字段拒绝"。

### 判定证据：真机日志特征行（先看这个再动手）

打开 arena.ai 失败后导出应用日志（首页 ⋮ → 导出日志，级别 INFO），核心会打印
（固定格式，与配置无关）：

- `DNS: arena.ai -> 104.18.14.206` —— 域名解析
- `Redirect: 104.18.14.206 -> cdn.rpnet.cc` —— 命中 CF ip 段规则
- `NAT64: 104.17.179.49 -> 2001:67c:2960:6464::6811:b331` —— **走 NAT64 出口**
- `Plan ...` —— 拨号计划

判定：
- 出现 `NAT64:` 行 → 走了 NAT64 网关出口（本 PR 的 L1 修复针对的路径）；
- **没有** `NAT64:` 行却仍被拦 → 拦截与 NAT64 无关 → 直接进入 L2/L3。

### 验证阶梯（按顺序，每步记录）

| 级别 | 操作 | 预期 / 判读 |
| --- | --- | --- |
| **L1（已上）** | 移除 `nat64_prefix`，保留 tls-rf | 恢复访问 → 根因确认为 NAT64 出口，修复完成。 |
| L2 | 若仍出拦截页：把两条 arena 规则 `mode` 改为 `direct`（去掉分片） | 恢复 → 嫌疑转向 tls-rf 分片被指纹识别；仍拦截 → 继续 L3。 |
| L3 | 对照实验：**不开 VPN**、同一网络访问 arena.ai | 不开 VPN 正常、开 VPN（L1/L2 后）仍被拦 → 工具侧仍有问题，回传导出日志；不开 VPN 也被拦 → 网络出口本身被 arena 拦截，该核心只有直连出口（无远程节点），需换网络验证。 |
| 反向信号 | L1 后从"拦截页"变成"连接失败/超时" | 说明原生 IPv4 被墙、NAT64 曾是必要的 → 恢复 `nat64_prefix` 并在本行记录，另行寻找可用出口。 |

### 附注

- 上游同组规则的 `chatgpt.com`、`claude.ai`、`openai.com` 等仍带 `nat64_prefix`
  （未收到拦截反馈，本次未动）。若后续同样被拦，可用同一修法逐条移除。
- 本判断无法在开发沙箱内直连 arena.ai 验证，以真机 L1–L3 结果为准回填本文件与
  defect-remediation.md。

---

## 通用注意

- 每步记录机型、Android 版本、构建提交、时间、结果；失败保留截图与应用内日志
  （导出前遮盖 IP、域名、订阅链接等个人信息）。
- 精简配置与修改后的默认配置都通过导入/编辑走正常校验路径，
  不绕过"未知字段拒绝"等安全限制。
- 与 [device-verification.md](device-verification.md) 用例 5（配置编辑与大规则）、
  用例 6（有条件）配合执行；测试前后确认 VPN 基本连通性。
