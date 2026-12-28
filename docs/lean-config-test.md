# 精简配置 A/B 与 arena.ai Cloudflare 拦截排查

本文件配套 [device-verification.md](device-verification.md) 使用，覆盖两件事：

- **实验 A**：真机卡顿（#4/#6 优化后依旧）是否由规则数量 / 规则拆分引起；
- **实验 B**：arena.ai 拦截/连不上的最终定性（NAT64 必要性）与真机回填。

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

1. **配置侧**：上游基线（`7bb67b4`）有 175 个域名键 + 6 个 IP 键，其中很多键是
   用 `;`、`|`、括号表达多个匹配模式。#1 将它们拆成 **612 个域名模式
   （329 精确 + 283 通配）+ 165 个 IP 模式 = 777 个 expanded patterns**。
   本分支现已按完全相同的 policy 等价归并，并限制组合键长度：磁盘/UI 是 **94 个域名组 + 7 个 IP 组 = 101 行**，Go 加载时仍展开为原来的 777 个匹配模式。
2. **UI 侧**：规则页把配置中的分组按域名 / IP 两部分显示；一组是一个可编辑项。

精简配置仍是对“规则体积/结构”的对照，其余字段不变。真机反馈为**精简配置也没有缓解卡顿**，因此规则数量不是唯一根因，且不能解释所有卡顿。

### arena.ai 被 Cloudflare Blocked

真机访问 arena.ai 出现 Cloudflare 拦截页（"you have been blocked" 一类）。
根因与设备验证结论见下文实验 B；默认配置已保留已验证的 NAT64 路径。

---

## 实验 A：卡顿是否由规则引起

### 精简配置说明

`docs/config_lean.json`（约 1.5 KB）：

- **规则**：域名 3 条（`arena.ai`、`*.arena.ai`、DoH 入口 `xwfpeb16ii.cloudflare-gateway.com`）
  + IP 4 条（`10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`、`fc00::/7` 直连），
  对照默认 101 个存储组 / 777 个展开匹配模式；
- **与默认配置逐字节一致**的字段：`dns`、`ttl_probing`、`default_policy`、
  `log_level`、`socks5_address`、`http_address`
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
5. **对照**：切回默认配置（101 个存储组，核心展开 777 个匹配模式）重复同样动作。
6. **记录**：每步的时间、是否卡顿及程度、保存失败提示；保留应用内日志。

### 判读

| 精简配置 | 默认配置 | 结论 / 下一步 |
| --- | --- | --- |
| 不卡顿 | 卡顿 | **规则相关**（体积或拆分结构）。下一步按规则量二分：手工裁出 ~200 条、~400 条两档再测，定位是"绝对数量"还是"某段规则/某种结构"（如通配条目、某族域名）触发。 |
| 卡顿 | 卡顿 | **已回填：精简配置同样卡顿**。规则体积不是唯一根因；用优化版 release APK 做同机 A/B 后，采集 Android Studio CPU/System Trace，重点看 UI 主线程、GC、Compose 重组、后台 worker 与网络回调。 |
| 不卡顿 | 不卡顿 | 卡顿未复现，回到 device-verification.md 用例 5 记录环境差异（机型、温度、后台）。 |

---

## 实验 B：arena.ai 拦截/连不上（已定性）

### 现象与排查（简）

访问 arena.ai 先后出现三种状态：#6 时期 Cloudflare 拦截页 → 按 L1 移除
`nat64_prefix` 后变成"连不上" → 恢复 NAT64 后立即恢复访问。期间做过 #6 全量
21 文件审计（无路由改动）与配置播种时间线分析，最终以真机结果定性
（过程细节见 git 历史）。

### 最终结论（真机回填，2026-12-20）

- **tls-rf 解决 GFW 对 TLS/SNI 的干扰**（TLS 记录分片抗重置）；
- **NAT64 解决 arena.ai 对中国地区 IP 的主动封锁**：本机原生 IPv4 出口被 arena
  拒绝（拦截页/连接失败），改经 `2001:67c:2960:6464::/96` 网关出口后被接受。
  日志证据：`Plan target: domain=arena.ai target=[2001:67c:2960:6464::6812:530f]:443`
  与 `NAT64: <v4> -> <v6>` 行；
- 因此 arena 规则必须开启 NAT64：`dee0101` 的移除属误判，**已撤回**。
  现写法为规则级 `nat64: true` 勾选 + 全局 `nat64_nodes` 节点池（规则里不再写
  前缀）；`cdn.rpnet.cc` 优选重定向（只换 CF 边缘、不改源 IP）保留。

### Go 回归测试（config_lean_test.go、config_default_seed_test.go，随 CI 执行）

- `TestConfigDefaultSeedInvariants`：种子配置通用不变量（`default_policy` 不强制
  NAT64、每条 `nat64: true` 规则经匹配器可达且合并后保持勾选、host 钉死规则
  解析正确、`nat64_nodes` 恰为三个默认前缀）；
- `TestPlanRequestNat64RidesPoolEgress`：合成域名的行为测试钉住完整路由决策
  （CF 段优选重定向在前、经节点池 NAT64 合成在后，目标为合成 IPv6）；
- `TestDocsLeanConfigStaysMinimal`：精简配置可解析、规则集极小、节点池为默认
  三节点、NAT64 勾选有池可走；
- `TestDomainMatcherPrecedenceSynthetic`：匹配器优先级（精确 > 通配、深通配优先）。

### 日志判读（保留）

`DNS:`（解析）→ `Redirect: <v4> -> cdn.rpnet.cc`（CF 段优选）→
`NAT64: <v4> -> <v6>`（NAT64 合成）→ `Plan target=[...]:443`。
出现 `NAT64:` 行 = 出口按设计走网关，属正常；导出日志（首页 ⋮ → 导出日志）。

---

## 通用注意

- 每步记录机型、Android 版本、构建提交、时间、结果；失败保留截图与应用内日志
  （导出前遮盖 IP、域名、订阅链接等个人信息）。
- 精简配置与修改后的默认配置都通过导入/编辑走正常校验路径，
  不绕过"未知字段拒绝"等安全限制。
- 与 [device-verification.md](device-verification.md) 用例 5（配置编辑与大规则）、
  用例 6（有条件）配合执行；测试前后确认 VPN 基本连通性。
