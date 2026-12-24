# DNS 上游与 MicroG 推送测试

## 默认配置（本版已恢复原节点）

测试版默认保留用户原先在用的 Cloudflare Gateway DoH：

- `https://xwfpeb16ii.cloudflare-gateway.com/dns-query`
- 用户实测可用的 Google DNS64 IPv6 DoH：`https://[2001:4860:4860::64]/dns-query`

运行时并发向这两个已配置节点发出查询，首个有效响应返回；不是多数派投票，每个节点都会看到查询域名。原 Cloudflare Gateway 没有删除。保留它是基于上传日志：其中统计到 **1,851 条 `DNS upstream` 成功记录、352 条该 Gateway 的 DoH header deadline 超时**，说明它有间歇性延迟/超时，但并非全程不可用。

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

## MicroG 主动推送验证

1. 在 MicroG 设置打开 **Google Cloud Messaging / 云消息**，确认启用、目标应用已注册/已连接。若此处未连接，先解决 MicroG 服务状态。
2. 准备一个自己有权限配置的 Firebase 测试应用：Firebase 项目包名/签名匹配，应用集成 Firebase Messaging SDK，并取得当前安装实例的 FCM token。
3. 在 Firebase Console 的 Cloud Messaging 中向该 token 发送测试通知；若应用支持，再发送带唯一 ID 的 data message。先测前台，再测后台/锁屏状态。
4. VPN 开启后发送另一条新 ID 的通知；检查设备是否收到，并在日志中确认 `mtalk.google.com` 不再映射到 `8.137.102.117`，同时观察新地址连接结果。关闭 VPN 后再发一条作为对照。
5. 若 VPN 开启时才失败，导出完整日志，并附 DNS 节点测速结果；不要公开分享 FCM token。

只有 Firebase 实际向该 token 发出通知并由设备收到，才是主动推送闭环；MicroG 页面显示“已连接”不等于消息已送达。本仓库没有连接你的 Firebase 项目，也没有做真机推送验证。
