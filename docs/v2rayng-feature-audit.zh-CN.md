# v2rayNG 功能对照审计（订阅专题 + 可借鉴功能清单）

> **决议（2026-12-26）：订阅功能与「进化模式」直接彻底删除，不做补强。**
> 理由：我们的配置是自维护的私有格式，与上游（Clash/Xray 生态）不兼容，
> 做不出有意义的订阅体验；要通用代理能力不如直接用 v2rayNG。
> 本文档第 2–5 节保留为对照记录，第 7 节节奏作废。

> 基于 2026-12-26 拉取的 v2rayNG `master` 源码与本仓库 test-52.1 基线 +
> 已合入的选择性优化（WARP 恢复、NAT64 池化、QUIC SNI 嗅探等）对照。
> 目的：①说清我们现有「订阅」到底是什么、和 v2rayNG 的订阅为什么没法直接比；
> ②列出 v2rayNG 哪些功能值得我们加（按契合度分档）；③标出已有等价物，避免重复造轮子。

## 1. 我们现在的「订阅」是什么

`SubscriptionScreen`（标题在 UI 里就叫「配置订阅」）管理的是**整份 Lumine 配置的订阅列表**，
本质上是 Clash 的「profile 订阅」：

- 数据模型只有 5 个字段：`id / name / url / config_name / updated_at`
  （`model/SubscriptionProfile.kt`）。
- 添加流程：填名称 + URL → `ConfigRepository.downloadConfig()` 下载 →
  **必须能解析成我们自己的 `LumineConfig` JSON**（否则报错「订阅内容不是有效的
  Lumine 配置 JSON」）→ 存为一份命名配置并登记到订阅列表。
- 操作：应用（切换当前配置）、手动刷新单个 / 全部刷新、删除（连本地配置一起删）。
- 有 HTTP 明文警告、导入进度展示、URL 去重；请求头固定
  `User-Agent: LumineAndroid/1.0`。

局限（这也是「从来没用过」的原因）：

- **只能订阅我们自己格式的整份配置 JSON**。机场类订阅 URL（返回 Base64 分享链接）
  喂进来必然解析失败；固定 UA 也决定了服务端给我们什么内容完全不可控。
- 只能**手动**刷新：没有自动更新定时器（无 WorkManager / 开机触发）。
- 不解析响应头：没有流量用量（`subscription-userinfo`）、到期时间、配置标题等元信息。
- 没有节点概念：配置里根本不存在「服务器节点」列表（我们的配置是策略）
  ——`default_policy`、`domain_policies`、`ip_policies`、`nat64_nodes`、DNS、WARP。
  出口只有直连 / WARP / socks5（到 WARP）/ block / fake_ttl 等几种模式，
  **核心没有 vmess/vless/trojan/ss/hysteria 等代理协议的实现**。
- 无分享链接导入、无二维码扫码、无深链导入（`vmess://`、`vless://`、`ss://`、
  `trojan://`、`hy2://` 在整个 Android 代码里都不存在）。

所以它唯一能用的场景是**分发自维护的分流策略配置文件**（自己把
`config_default.json` 挂到某个 URL 上），等价于「配置源」，与机场订阅不是一个层级。

## 2. v2rayNG 的订阅是什么

v2rayNG 是 Xray 核心的前端，它的「订阅」是**节点订阅**：

- 一个订阅 URL 对应一组**服务器节点**（一个 group）。模型（`SubscriptionItem.kt`）：
  `remarks / url / enabled / autoUpdate / updateInterval（默认 1440 分钟） /
  prevProfile / nextProfile / filter / userAgent / requestHeaders /
  allowInsecureUrl / usageInfo`。
- 更新流程（`SubscriptionUpdater` + `AngConfigManager.updateConfigViaSub`）：
  WorkManager 周期任务（开机也会重排）→ 按自定义 UA/请求头下载 →
  解析 `subscription-userinfo`、`profile-title` 等响应头存用量信息 →
  内容解析链：先 Base64 解码后逐行解析分享链接，失败再按原文逐行解析，
  再失败按「自定义整包配置」处理（整份 Xray JSON）、文本里若混有 URL 行则
  批量当新订阅导入（`importBatchConfig`）。
- 支持的分享链接协议（`fmt/` 目录）：VMess、VLESS、Trojan、Shadowsocks、
  SOCKS、WireGuard、Hysteria2、MASQUE，另有 v2rayN 格式与自定义出站 JSON。
- 更新时用 `prevProfile/nextProfile` 按备注名把之前选中的节点映射到新列表，
  避免订阅刷新后当前节点丢失；`filter` 可按关键词过滤节点；
  `pref_auto_test_after_update_subscription` 可在更新后自动测速并按结果排序。
- 用户从分组里选**一个节点**作为当前出站，Xray 核心负责按该协议拨号。

## 3. 本质区别与「能不能比」

| 维度 | 我们（Lumine） | v2rayNG |
|---|---|---|
| 订阅对象 | 整份分流策略配置（一个文件一份策略） | 一组代理节点 |
| 内容格式 | 只认自家 JSON | Base64 / 分享链接文本 / 整包 JSON 三路兼容 |
| 选择模型 | 选一份配置整体生效 | 选一个节点出站 |
| 更新 | 手动刷新 | 自动更新（周期、开机、过滤、用量展示） |
| 核心依赖 | 自研 enimul：直连/WARP/NAT64/DNS 策略 | Xray：多协议出站生态 |

结论：**两者不能直接比**。我们的订阅是「配置分发渠道」，v2rayNG 的订阅是
「代理节点供应链」。要让我们的订阅吃机场链接，前提是核心先能拨号那些协议——
那是换/扩核心的工程，不是改 UI 能解决的。

可选路线（按成本递增，供决策）：

1. **保持定位、补齐配置订阅体验**（推荐先做）：自动更新、响应头元信息解析、
   UA/自定义头可配、失败不覆盖旧配置。成本低，与现有 WARP/NAT64 策略定位一致。
2. **最小节点子集**：只加 SOCKS5/HTTP 出站节点 + `socks://` 分享链接导入
   （可指向自建 socks5、WarpSOCKS 等）。能覆盖「有现成 socks 入口」的场景，
   但吃不到主流机场订阅。
3. **引入多协议核心**（sing-box 或 Xray 的 Go 库）：一次解决 ss/vmess/vless/
   trojan/hy2/tuic 全部协议与订阅生态，但等于更换引擎 + UI 模型大改，
   与当前自研策略核心的定位冲突，须单独立项评估，不建议顺手做。

## 4. 值得我们加的功能（按契合度分档）

### 高优先（与现有定位契合、成本低）

- **订阅自动更新**：学 v2rayNG 的 `autoUpdate + updateInterval + WorkManager +
  开机重排`；手动刷新后重置计时；更新失败保留旧配置并记录下次时间。
- **订阅元信息解析**：解析 `subscription-userinfo`（已用/总量/到期）、
  `profile-title`，在订阅卡片上展示（v2rayNG `SubscriptionInfoParser` 是纯函数，
  有现成 JVM 测试可参照其字段语义）。
- **深链导入**：注册 `lumine://import?url=...` （及 `http(s)://` 分享链接唤起），
  类似 v2rayNG 的三方唤起导入。成本小，协作分发方便。
- **二维码导入**：扫码 / 相册识别导入配置或订阅 URL（v2rayNG 的
  `share2QRCode` + 扫码导入）；出口分享也补二维码。
- **健康度可视化 + 测速排序**：v2rayNG 的真实延迟测试（real-delay test、
  `pref_delay_test_url`、测后自动排序/自动删坏节点）思路，移植到我们的
  NAT64 节点池与 WARP 端点选择：池子已有探针和健康冷却，但 UI 不呈现
  延迟/连败状态，用户遇到选路问题无从判断。把探针结果做成列表页 + 一键重测。
- **一键备份/恢复**：现有的是单个配置导入导出；补订阅列表 + 全部配置打包备份
  （zip/json），对应 v2rayNG 的备份恢复入口。

### 中优先（结构性增强）

- **远程规则集**：v2rayNG 的 `pref_routing_ruleset`（URL 规则集增量启停）模式，
  对应到我们是 `domain_policies`/`ip_policies` 的远程规则集文件：
  本地策略 + 远程规则集合并、单独更新/启停。适合把 Pixiv/YouTube 等社区维护的
  规则做成可订阅更新，而不侵入核心种子。
- **按应用代理语义审计**：我们有分应用路由，对照 v2rayNG 的
  `per_app_proxy`（仅代理列表 vs 绕过列表两种模式）检查默认语义是否一致、
  列表与包名归属查询失败时的兜底（此前 `-1` 全拒已修一轮，值得借其
  「列表外默认行为」表述在 UI 上讲清）。
- **连接/流量统计呈现**：核心已有 `session_stats`，v2rayNG 有实时连接数与
  流量显示；把每策略/每出口的计数在 UI 做成可读面板，替代现在翻日志排查。
- **FakeDNS / 嗅探语义对齐**：v2rayNG 的 `sniffing {enabled, routeOnly,
  destOverride}` 与 `fake_dns_enabled` 是成套开关+语义说明；我们有 TCP SNI
  嗅探、fake-ip 回收、本轮新增 QUIC 嗅探，建议补一个统一的「嗅探设置」区：
  开关、routeOnly（嗅探失败是否阻断）语义、FakeDNS 开关，与其对齐命名。
- **least-load 式自动选路呈现**：v2rayNG 的 observatory（least-load/least-ping
  采样策略）对应我们的 NAT64 池序 + 健康冷却、WARP 端点选择；可借其采样
  参数（间隔/超时/样本数）的 UI 模型，把池序从「写死顺序」升级为可选策略。

### 长期 / 视定位决定

- 多协议节点体系（路线 3）：协议生态、节点列表模型、策略组/链式代理
  （v2rayNG 的 `POLICYGROUP`/`PROXYCHAIN`）都建立在它之上，不换核心不做。
- Mux（多路复用）、XHTTP/REALITY 等 Xray 专属能力：同上，不适用自研核心。

## 5. 我们已有等价物（不要重复造）

- TCP SNI 嗅探 + 本轮 QUIC SNI 嗅探（≈ v2rayNG 的 sniffing destOverride 同类能力）。
- 分应用代理（AppRouting）、开机启动拉起（`keepalive/BootReceiver`）。
- 配置导入/导出（`importConfigUri`/`exportConfigJson`）≈ 其「自定义整包配置」入口。
- TLS 分片（core `fragment.go`）≈ 其 fragment 设置的对应实现。
- 探针去抖 + 拨号等待、NAT64 池健康转移 ≈ observatory 的故障转移雏形（主语义更偏
  「连通性保活」而非「测速选优」，这正是第 4 节高优先项要补的那块）。

## 6. 借这次对照发现的语义问题线索（后续单独立项审计）

- 「订阅」命名误导：UI 在与机场用户沟通时极易被理解为节点订阅，
  建议改名「配置源」或在空状态文案里明说「这里订阅的是整份 Lumine 配置」。
- 嗅探失败语义：TCP 侧有 `failOnUnknown` 类的历史包袱，QUIC 侧本次实现选了
  「失败降级为 IP 路由」；两条路径的嗅探失败语义需要统一成一个显式策略，
  否则同一站点在 http2/http3 下行为不一致（Firefox 被拦事件正是此类）。
- FakeIP 回收优先级：IP 命中策略与 fake-ip 域名回收的先后，直接决定
  App 自解域名场景下是否误判（此前 `-1` 归属问题同属此类）。
- 延迟测试的语义陷阱：v2rayNG 也踩过「测 TCP 连通≠真实可用」的坑，
  我们做 NAT64/WARP 健康度呈现时须区分拨号成功、TLS 握手、HTTP 往返三档。

## 7. 建议节奏

1. 先补「高优先」前三项（订阅自动更新 + 元信息 + 深链/二维码），
   这是纯应用层改动，不动核心，收益直接对应「订阅简陋」的体感。
2. 健康度可视化与远程规则集各做一版设计评审后再动代码。
3. 多协议节点（路线 3）单独评估：若要做，建议以引入成熟核心库
   （sing-box 或 Xray）为前提另开分支，不在现有 enimul 上逐个协议手写。
