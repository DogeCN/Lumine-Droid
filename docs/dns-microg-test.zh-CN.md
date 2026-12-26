# DNS 上游与 MicroG 推送测试

## 默认配置（只启用已验证稳定的原节点）

测试版默认只启用用户原先在用的 Cloudflare Gateway DoH：`https://xwfpeb16ii.cloudflare-gateway.com/dns-query`。它不会再与 Google DNS64 混合竞速；Google `https://[2001:4860:4860::64]/dns-query` 仍在编辑器候选中，供用户手动测通后再决定是否添加。

这是根据两份日志和你的网络实测做的保守默认：旧日志里原 Gateway 有 **1,851 条 `DNS upstream` 成功记录、352 条 DoH header deadline 超时**，表现为多数成功、间歇偏慢；最新日志在加入 Google DNS64 后，`ipv4only.arpa AAAA` 有时返回 `64:ff9b::/96` 合成记录、有时没有。`64:ff9b::/96` 是 DNS64/NAT64 地址；最新附件中 **60/73 条连接超时目标属于该前缀**。这提示当前链路可能无法可靠承载这些合成地址，因此不应让它与旧节点一起自动竞速。Google 官方也将 DNS64 限定在有相应 NAT64 网关的网络，并建议不要与其他 IPv6 DNS 地址混配：[官方说明](https://developers.google.com/speed/public-dns/docs/dns64)。

保留一个默认节点意味着默认解析不再有上游并发备份；等有你当前网络实测稳定的第二节点，再加入 `upstreams` 并恢复竞速更稳妥。

## Cloudflare Gateway 为什么可能更稳

配置中的精确域名规则把 `xwfpeb16ii.cloudflare-gateway.com` 的连接目标优选到 `cdn.rpnet.cc`；该规则未单独声明 mode，因此继承默认 `tls-rf`，会对 DoH HTTPS 连接的 TLS ClientHello 做分片。最新日志确实显示 `cdn.rpnet.cc` 被解析到 Cloudflare 地址。这种“选址 + 分片”**可能**是运行时 Gateway 稳定的因素，但仅凭相关性不能断言就是唯一原因。

还要区分运行时和测速：DNS 页面调用独立探测器，使用 standalone 直连，不走 `genDoHDialFuncFor`，因此不会套用 `cdn.rpnet.cc` 这条 host 重定向或 TLS-RF。若说的是 UI 的“全部测试”结果，Gateway 成功不能归因于这条分流规则；它说明当时该 DoH endpoint 的原始直连可用。现有日志没有按每个查询记录具体命中的上游，所以无法从这份日志做严格 A/B 归因。

日志还显示，旧配置查询 `mtalk.google.com A` 得到 `mobile-gtalk.l.google.com` 和 `108.177.97.188`，随后连接计划仍将 `mtalk.google.com:5228` 固定到 `8.137.102.117`，并有 **74 次**该地址的连接超时。这正是独立 `mtalk.google.com` 策略要解除的问题。该附件记录的是旧配置行为，不是本次新 APK 的设备验证。

## 可选 IPv6 候选

DNS 节点编辑器保留了以下**手动添加/测试**候选，不会自动全部塞进默认并发列表：

- Google DNS64 配对地址 `https://[2001:4860:4860::6464]/dns-query`。Google 文档将 `2001:4860:4860::64` 和 `::6464` 作为 DNS64 一对地址，并说明 DNS64 需要网络能访问使用 `64:ff9b::/96` 的 NAT64 网关；不符合条件的网络不要启用这对地址。参见 [Google Public DNS64 官方说明](https://developers.google.com/speed/public-dns/docs/dns64)。
- Google 标准 DoH：`https://dns.google/dns-query`，引导 IP `2001:4860:4860::8888`。使用 hostname URL 可让 TLS SNI/证书校验对应 `dns.google`；Google 标准 DoH endpoint 见[官方传输说明](https://developers.google.com/speed/public-dns/docs/secure-transports)，标准 IPv6 resolver 地址见[官方地址说明](https://developers.google.com/speed/public-dns/docs/using)。
- Cloudflare 标准 DoH：`https://cloudflare-dns.com/dns-query`，引导 IP `2606:4700:4700::1111`。Cloudflare 官方公开了该 IPv6 地址及 DoH 支持：[地址](https://developers.cloudflare.com/1.1.1.1/ip-addresses/)、[DoH](https://developers.cloudflare.com/1.1.1.1/encryption/dns-over-https/)。
- Quad9 DoH：`https://dns.quad9.net/dns-query`，引导 IP `2620:fe::fe`；官方列出的服务 endpoint 和 IPv6 地址见 [Quad9 服务说明](https://docs.quad9.net/services/)。

这些资料只能确认服务商公布了 endpoint/地址，**不能证明它们在中国大陆当前网络中未被阻断或未被干扰**。因此它们只放在可选候选里，不替换已验证可用的 Gateway，也不作为默认节点。建议在节点页逐个“全部测试”，先记录结果，再按同一网络（Wi-Fi、移动数据分别测）逐个添加；如果 DNS64 的适用网络条件不确定，先不要把 DNS64 配对地址加入默认列表。

## DNS 节点测速含义

每个探测独立直连节点，发送一次 `example.com A` 查询，报告一次 RTT、返回的 A 答案以及递归上游是否置了 DNSSEC AD 标志。没有 AD 标志不再判定为探测失败；AD 是递归上游的标记，不代表应用本地完成了整条 DNSSEC 链验证。探测也不证明其它域名的纯净性、长期可达性或运行时代理线路表现。

## MicroG 主动推送

按用户要求，本轮暂按主动推送正常处理，不要求配置 Firebase 测试项目，也不把端到端主动推送验证作为交付前置条件。配置已修复 `mtalk.google.com` 的固定地址继承问题；这不等于本仓库做过真机验证。若之后确有推送故障，再根据当时日志决定是否需要更完整的主动测试。
