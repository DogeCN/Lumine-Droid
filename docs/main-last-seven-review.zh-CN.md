# main 最近七个提交复盘与根因方案

复盘范围：`bed0179..a05b1c2`（main 上最近七个功能提交）；对照基线：`7bb67b4`，即七个提交之前的代码。本文把“已复现/已由真机回填”“代码可证明”“尚待设备确认”分开，不把静态推断写成已验证事实。

## 一、逐提交复盘

| 提交 | 需求 | 实际解决 | 引入的问题、代价或未闭环项 |
| --- | --- | --- | --- |
| `bed0179` #1 — Harden DNS, NAT64, UDP filtering, network reset | DNS 劫持回退与 DoH bootstrap、不同 DNS mode 的缓存隔离、规则加载确定性、NAT64 校验、UDP 443 控制、网络重置错误可见；另包含 Android 包名/CI 发包改动。 | 延迟解析 DoH 上游、按 mode 隔离缓存与 singleflight；校验 NAT64 `/96`；增加全局/规则级 UDP 443；网络层检查 Go 返回错误；确定域名规则插入顺序。 | 默认配置从基线的 **175 个域名键 + 6 个 IP 键**扩为 **612 + 165**。大部分增长是把原有分号/分组键摊平成单条规则；Go 原本已能在加载时展开这些分组。运行时行为是否完全等价须靠冲突规则测试，而 UI/JSON 编辑成本和配置体积确实增加。排序虽然稳定，但同一 matcher slot 的重叠规则仍靠覆盖顺序解决，日志告警不等于冲突有明确语义。全局拦 UDP/443 也会改变非 QUIC UDP/443 流量行为。 |
| `54b8001` #2 — Force A-only under NAT64 | 修复带 `nat64_prefix` 的规则可能选择 AAAA 地址、导致绕过 NAT64 出口或无法合成；补 Meta 相关域名 NAT64 规则。 | NAT64 policy 强制 DNS mode 为 IPv4-only；Facebook/Meta 规则增加明确前缀，并补规则覆盖测试。 | 有意牺牲这类规则的原生 IPv6 解析。若把 NAT64 前缀误当通用加速项套到其他规则，流量出口会被改变；必须保持“仅在需要特定 IPv4 出口时显式配置”。 |
| `027fe05` #3 — Explicitly block UDP 443 for Meta | Meta 相关策略需要避免 QUIC 走与 TCP TLS 规避不同的通路。 | 对 Meta/Facebook 域名规则明确设 `block_udp_443: true`，并补默认配置测试。 | UDP/443 不只承载 QUIC；可能影响其他 UDP 服务。客户端回退 TCP 的行为、Meta 各域名/子域覆盖范围未由配置单测证明；应保留规则级 opt-in，而非无条件扩大到所有站点。 |
| `6cd9356` #4 — Android rule management | 规则列表筛选/排序不要阻塞 UI；编辑规则时同步 `port` 等策略字段。 | 搜索/排序移到后台流，列表使用稳定 key；配置仓库 I/O 放到 IO dispatcher，模型增加字段同步。 | 只优化列表的筛选/排序与个别 map 复制，未消除“读取—改动旧快照—整份配置写回”的竞态，也未解决配置序列化字段丢失。单测/合成数据无法证明低端真机卡顿已修复；后来真机反馈仍卡顿。 |
| `fbf348e` #5 — Heterogeneous DNS upstreams and caching | 支持混合类型 DNS 上游、回退、缓存与测速，并更新 DNS UI。 | 大幅改造 DNS transport、上游规范化/回退、typed cache、probe，并增加多上游/缓存测试。 | 复杂度显著增加；测速路径最初复用依赖核心已初始化的全局 policy/dialer，VPN 未启动时可能 panic。#6 才把 probe 改成 standalone dial。缓存及 fallback 的正确性依赖多层状态/测试，之后每个 transport 变更都需维持兼容。 |
| `d61f239` #6 — Configuration safety and VPN reliability | 修复 Android 配置字段丢失、配置写入竞态/失败不可见、大配置性能、网络事件重置及生命周期问题；扩充 CI/设备验证。 | 加入 `port`、`failOnUnknown()`、AtomicFile、写失败反馈、disabled snapshot 写失败回滚、DNS 局部读取；调整任务划掉/重启行为与网络身份跟踪；加入 JVM/仪器测试。 | `failOnUnknown()` 是防静默删字段的止血措施，不是无损兼容：只要用户配置或订阅有 Android 模型未知字段，就无法正常读取/编辑；已有的字段全集问题仍在。SharedPreferences 与配置文件仍是两个持久化介质，回滚不能覆盖进程在两次写入之间崩溃；仓库锁也不能自动使调用者传入的旧 `LumineConfig` 变成最新快照。近期变更虽有仪器测试，仍无真机网络/卡顿结论。 |
| `a05b1c2` #7 — Lean config / NAT64 conclusion / ship tool | 用极小配置隔离卡顿变量；纠正 arena.ai NAT64 结论；提供 CI 发包/哈希及测试工具。 | 新增 7 条规则精简配置、规则测试、A/B 步骤；把 `nat64_prefix` 恢复为 arena 规则必要条件并加行为测试；新增 artifact workflow。 | 后续真机反馈为精简配置也卡，证明规则体积不是唯一根因；arena 结论是该设备/出口的实测结论，适用于当前 arena.ai 规则目标，不应泛化成“所有中国站点都要 NAT64”。 |

## 二、已知问题的根因与最简稳健方案

### P0：配置字段被丢失 / 未知字段无法编辑

**根因**：Android 把 Go JSON 映射到固定 `LumineConfig`/`Policy` data class，再整体序列化保存。字段不在 Kotlin 模型中时，旧实现会静默丢掉；#6 改成拒绝未知字段，因此在“丢数据”和“不能打开配置”之间二选一。补一个 `port` 只能修一个字段，不能修跨版本配置契约。

**方案**：保留原始 JSON 文档作为唯一持久化事实；用已知字段生成 UI 的 typed view，用户只修改对应 JSON path，保存时将变更 patch 回原文档，未知字段原样保留。导入、编辑、订阅、导出共用同一 document/patch 层；未知的、UI 不可编辑的字段不能被重建或删除。逐步迁移后再移除全局 `failOnUnknown()`。先用“未知顶层字段 + 未知嵌套 policy 字段 + `port`”做往返性质测试。

### P0：配置编辑覆盖、禁用规则状态不一致

**根因**：调用方把完整、可能已过期的配置快照传给 `saveConfig`；`saveRule`、订阅刷新、禁用/删除、切换配置是不同协程。写入加锁只能让写操作一个接一个，不能阻止后写入拿旧快照覆盖新数据。禁用状态另放 SharedPreferences，使配置 JSON 与偏好设置无法跨崩溃原子提交。

**方案**：仓库提供基于最新文档的原子变换 API（例如 `updateConfig(name) { latest -> updated }`），在每配置一个 `Mutex` 内完成 read → transform → validate → atomic write；UI 不再传整份旧快照。禁用标记作为 Android 文档元数据放进同一个持久化原子文件；导出/交给 Go 前由同一层生成不含禁用规则/私有元数据的运行配置。这样配置与禁用态一次提交，不需要跨 SharedPreferences 做伪事务。若暂不改变格式，至少把所有变更入口串行化，并对跨文件故障做 journal/恢复测试，而非只测普通写异常。

### P1：DNS 测速可能 panic

**根因**：probe 与正常 VPN DNS 共享依赖全局配置、规则 matcher 或拨号器的初始化路径；设置页可在核心启动前测速。

**简洁解法**：探测器是独立、无全局状态的短生命周期客户端（当前 #6 的 standalone `net.Dialer` 方向正确），所有 transport 用例覆盖“核心未启动/重配置/取消”三种状态；不要为了测速启动或改写 VPN 核心。

### P1：网络变化反复 reset / 去抖丢最后状态

**根因**：Android 回调描述的是默认网络身份和链路能力两个不同维度。把每次能力变化都当成网络切换会重复清核心缓存；单纯按时间丢弃事件又可能丢掉最后的真实状态。旧网络迟到的 `onLost` 也可能覆盖新网络。

**方案**：以 `Network` 身份为唯一 reset 依据；同一 Network 的 `LinkProperties` 只刷新检测，不 reset。事件入队后按 generation 合并，只处理最新有效默认网络；对 `onLost(old)` 仅当它仍是当前身份才生效。`DefaultNetworkTracker` 已实现身份过滤的核心，但还要在真机验证 Wi-Fi/蜂窝快速切换、同网络 DNS/地址变化、无网络恢复；不要另叠一层固定时间 debounce。

### P1：Google 推送连接 5228 超时

**根因（高概率，尚未闭环）**：默认 `*.google`/Google 通配规则将匹配域名重定向到固定 IPv4 `8.137.102.117` 并带通用 HTTP 状态策略；推送端点（如 `mtalk.google.com`）不是普通网页流量，固定网页入口/HTTP 302 策略与 TCP 5228 长连接不匹配。日志里的 5228 timeout 是现象，具体受阻点还需按实际匹配到的 rule 与目标 IP 验证。

**方案**：先在真机日志确认 5228 的 hostname、最终 policy/target、是否触发 redirect；为推送域名加最窄的显式规则，绕过通用固定 host/HTTP status 策略，并在 Wi-Fi/蜂窝分别验证。不要直接宣称“直连必然可用”或改写既有用户配置；对默认配置更改需可回滚。

### P2：规则页/编辑仍卡顿

**根因候选**：#1 把合并规则拆成独立项目（基线 181 个 JSON 键增至 777 个）；UI 搜索结果每次输入仍需过滤、排序并物化完整 key 列表；编辑/保存需复制和序列化整张 policy map。#4/#6 只优化了部分计算与 I/O。真机反馈为精简配置也卡，故规则数量不是唯一根因。

**已做的低风险修复**：默认配置把完全相同 policy 的规则折叠为 semicolon 组，域名键从 612 降至 94、IP 键从 165 降至 7；展开后仍是原有 777 个匹配模式。复原与策略映射由指纹测试守护，组合键上限维持在基线长度量级。该更改减少 JSON/UI 行数，但**不会减少核心 trie 最终接收的模式数**。接下来用优化版 release APK 做同机 A/B；若仍卡，采样 Compose 主线程 trace、GC、后台 worker 与网络回调，而不是再猜规则或改 DNS。

### P2：多种保活机制重叠、系统限制恢复

**根因**：多个 Alarm/Job/Receiver/Worker 尝试恢复同一个 Service；Android 对后台启动有限制，而且“划掉最近任务”“进程被杀”“强行停止”语义不同。

**方案**：单一状态机记录用户显式停止意图与期望状态；明确一个主恢复机制，其他只作有界 fallback；任何重启都先检查 user-stop 状态。测试分别覆盖最近任务、进程回收、重启与强行停止，不给出系统无法保证的恢复时限。

### 已定性但必须保留的 arena.ai 配置

真机结论：对当前 arena.ai 访问路径，tls-rf 用于 TLS/SNI 干扰，`2001:67c:2960:6464::/96` NAT64 出口绕开该设备原生 IPv4 被拒的情况；`cdn.rpnet.cc` 是优选边缘重定向。`NAT64:` 与合成目标日志是验证证据。不要再以“看起来是 Cloudflare”就移除 NAT64；也不要把这个单一目标的结论泛化到其他域名。

## 三、建议执行顺序

1. 不回滚 DNS mode 隔离、NAT64 校验/A-only、arena.ai NAT64 行为测试、独立 DNS probe 和失败可见性；这些有明确正确性收益。
2. 默认配置已按等价 policy 合并为短 semicolon 组，并用展开模式/策略指纹守护；真机精简配置无改善已回填。下一步在同设备测试本分支优化版 release，并用 trace 定位剩余卡顿。
3. 以原始 JSON document + patch、仓库级串行变换、同一文件原子提交取代“完整 data class 重写 + 未知字段拒绝 + 双存储回滚”。这是配置安全/简洁性的核心重构。
4. Google 推送规则先观测实际匹配链路，再增加最窄豁免并设备验证。
5. 网络与保活问题保留自动化回归，但最终验收需真机；CI 模拟器通过不能代替厂商后台策略验证。

## 四、补充：是否可能是构建方式导致全局卡顿？

**可能，且目前应优先排除；但不是因为最近七个提交改了编译优化参数。** 对照当前上游 `SniShaper/lumine-for-android` 的 `main`，其 HEAD 是 `7bb67b4263c6cdd17ef9e7341d56476d13943d77`，正好是本分支七个提交之前的基线。`7bb67b4..HEAD` 的 `android/app/build.gradle` 唯一差异是 `applicationId` 从 `com.moi.lumine` 改成 `com.moi.lumine.custom`；Gradle/AGP/Kotlin 版本、compile options、Go AAR 的 strip/trimpath flags 没有变化。包名本身不应造成普遍卡顿。

不过，**最容易造成“上游顺滑、本分支处处卡”的对比偏差是 APK variant 不同**：本分支 CI 上传的是 `assembleDebug` 产物；`debug` 默认不启用 R8/minify，而 release 配置启用 `minifyEnabled` 与 `shrinkResources`。如果上游装的是公开 release、分支装的是 CI debug sideload APK，结果不能归因于代码差异。Go AAR 两边并不会因为 Android `debug/release` 自动切成 `-N -l` 未优化构建；CI 明确使用 `-ldflags="-s -w -buildid=" -trimpath`。

### 最小判别实验

1. 在同一台设备、同一温度/电源状态、只启用一个 Lumine VPN 的条件下，比较“上游 release”与“本分支 release”，不要拿上游 release 对比本分支 debug。分支 release 应使用与 debug 相同 Go 源码构建的 AAR；先确认 APK 的 `debuggable`、ABI、包名及 `versionName`。
2. 再做分支自身的 debug/release 对比。若只有 debug 卡，指向 Android/JVM 未优化或调试构建开销；若两者都卡，构建 variant 不是主因。
3. 若上游 release 顺滑而分支 release 卡，确认同 ABI、同设备、同配置和同应用后台/VPN 状态后，差异就落在最近七个提交的运行时代码，而不是 Gradle 设置。此时先用 Android Studio CPU/System Trace 定位主线程长帧、后台 CPU、GC 与网络回调；精简配置不缓解已排除了“规则条目数是唯一原因”，但没有排除 DNS、网络 reset、Compose recomposition 或周期任务。
4. 注意 `.custom` 包名允许与上游应用并存；两个应用可能同时保留后台服务/恢复任务。测试时确认只有一个 VPN/一个活动实例，且比较前后台状态一致。包名差异适合解释系统状态/并存差异，不足以直接证明性能回归。

**判断**：构建方式是可信候选，尤其是 debug 对 release 的误比较；但当前 Gradle 改动本身几乎可排除为根因。要把问题归到“构建”还是“最近运行时变更”，关键证据是同机同条件下的 branch-release 对 upstream-release 对照。

**后续实施说明**：本次后续改动只调整默认规则的等价分组与测试/构建流程，不改变任一 pattern→policy 映射、路由、DNS 或 Android 用户配置格式。未知字段无损读写、配置多存储原子性和 Google 推送目标仍需单独设计与设备验证，不在这轮冒险改默认行为。
