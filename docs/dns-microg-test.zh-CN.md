# DNS 并发上游与 MicroG 推送测试

此测试配置已合并进应用默认配置 `android/app/src/main/assets/config_default.json`，和默认策略一起生效；不需要手动拼接另一份残缺 JSON。

## 本次变更

- 默认配置并发使用三个 DoH 上游：Google Public DNS（`8.8.8.8` 引导）、Cloudflare（`1.1.1.1` 引导）和 Quad9（`9.9.9.9` 引导）。连接仍以 DoH URL 中的域名做 TLS 证书校验；`bootstrap_ip` 只固定 TCP 连接目标，避免为了连接 DoH 服务先依赖待测试的 DNS。
- 运行时对每个查询同时向配置的上游发请求，第一份通过 DNS 报文基本一致性校验（ID、问题项、响应码）的有效响应先返回；这降低单个节点卡住造成的等待，但**不是多数派投票**，也不能仅凭节点名称保证没有 GFW 干扰或污染。每家上游都会看到查询域名；本配置优先考虑加密传输、独立运营方和 DNSSEC 验证支持，不声称这些节点在用户网络中已实测可达或绝对无污染。
- 节点页“全部测试”并行做独立直连探测：查询 `example.com A`，要求上游返回 DNSSEC AD 标志及预期的 `93.184.216.34` 答案，并显示 RTT。此探测不经过应用代理路线，不代表所有域名、网络和时段都可靠；AD 是递归上游的验证声明，不是应用自行执行完整 DNSSEC 链验证。失败时可换 Wi-Fi/移动网络分别测试，不要把失败的节点判为污染证据。
- `mtalk.google.com` 有精确域名策略，设为 `direct`、`prefer_ipv4`，不继承 Google 通配规则的固定 `8.137.102.117`、HTTP 302 或 TLS 1.3 限制。其解析地址随当前 DNS 答案变化。其他 Google 域名仍按原有通配策略，不在本次变更范围。

## MicroG 主动推送验证

1. 在 MicroG 设置中打开 **Google Cloud Messaging / 云消息**，确认已启用，且目标应用显示已注册/已连接。不同 MicroG 版本的页面名称可能不同。若 MicroG 尚未登录或云消息服务本身未连接，先解决这一层，VPN DNS 策略无法替代它。
2. 选择一个你有权限配置的 Firebase 测试应用，确保它已集成 Firebase Messaging SDK，并通过 `FirebaseMessaging.getInstance().token`（或应用自己的诊断页）取得当前安装实例的 FCM token。该应用必须在 Firebase 项目中注册正确的 Android 包名与签名。
3. 在 Firebase Console 的 Cloud Messaging 中向这个 token 发送一条测试通知；如果应用支持，也发送一条带唯一测试 ID 的 data message。前台、后台各测一次；后台测试时锁屏等待至少一分钟，再检查通知和应用回调记录。
4. VPN 开启后重复发送一条不同 ID 的测试消息；随后在 MicroG 云消息页观察连接状态，并在 Lumine 日志导出中检查 `mtalk.google.com` 对应连接是否不再指向 `8.137.102.117:5228`，同时关注新解析地址的连接是否成功。再关闭 VPN、恢复网络后复测一次，作为对照。
5. 若 Firebase Console 的 token 测试收到消息，而自定义 data message 未收到，检查应用后台限制、电池优化、通知权限及 Firebase 配置；若 VPN 开启时才失败，保存同一时间段的完整日志和 DNS 节点探测结果。请避免公开分享 FCM token（它是设备/应用实例标识）。

只有 Firebase 端实际向该 token 发出通知并由设备收到，才算主动推送闭环；MicroG 页面显示“已连接”本身只证明连接状态，不等同端到端送达。本仓库没有接入用户的 Firebase 项目，也没有进行真机推送验证。
