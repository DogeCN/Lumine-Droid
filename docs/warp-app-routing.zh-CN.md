# WARP 按应用出口（实验）

Lumine 可选地启动一个进程内的 Cloudflare WARP 用户态客户端，并通过现有单个 Android VPN TUN 按连接来源 UID 将选中的应用送到 WARP；未选中的应用仍使用原 Lumine 出口。它不是第二个 Android VPN，也不会替换当前 DNS 配置。

## 目前的实现选择

- WARP 数据面复用 MIT 许可的 `github.com/SlasshyOverhere/warp-sdk`（WireGuard + gVisor 用户态网络栈）；Lumine 通过其本地回环 SOCKS5 入口代理 TCP 和 UDP。
- Cloudflare 连接在应用自己的进程中建立；Lumine 已将自身排除在 VPN TUN 外，避免 WARP 隧道外层 UDP 回流。
- 按应用归属使用 Android 10+ 的 `VpnService.getConnectionOwnerUid`，再将 UID 对应包名与用户选中的 WARP 应用比较。Android 无法可靠识别来源时，不会静默把该流量改走普通直连。
- 白名单模式会把 WARP 应用也加入 VPN 白名单；绕过模式下，WARP 选择优先于绕过列表。应用归属设置在代理启动时读取，修改后需要重启代理。

## 外部条件与尚未验证项

- 该客户端会向 Cloudflare 注册并保存一个匿名 WARP 设备身份；这不是共享的公共出口池，也不使用用户 WARP 团队凭据或继承团队策略。身份保存在应用私有目录 `files/warp/`，其中私钥文件由 SDK 以私有文件权限保存。
- 当前只实现 WireGuard 传输，建立外层线路需要设备网络可达 Cloudflare WARP WireGuard 端点（通常 UDP 2408）。没有可用 MASQUE 回退；外层 UDP 被阻断时 WARP 出口会失败。
- 首次注册、隧道握手及出站探测可能耗时数秒。隧道未就绪或探测失败时，选中应用不会静默降级为直连；日志会记录 WARP 状态。
- 公开 SDK 与依赖能否在所有 Android ABI/系统版本上正常编译、Android 的五元组 UID 归属能否覆盖所有应用流量，以及目标网络是否放行 UDP 2408，都需要实际设备验证。本次代码变更尚不等于这些条件已通过实测。

## 建议试水步骤

1. 构建并安装 arm64 debug 包；Android 10+ 上在“分应用路由”里只勾选 Telegram 的 WARP 列。
2. 重启 Lumine，查看日志是否出现 `WARP tunnel ready` 和 `App route: WARP`，并检查 WARP 失败/无法识别归属日志。
3. 先测试 Telegram TCP 消息收发；再分别测试 Pixiv 图片/API 和 Aurora Store 下载。此时不要把 DNS 命中或 TCP 建连日志当作应用功能成功。
4. 如果 WARP 握手失败，确认该网络的 UDP 2408 可达；如果应用归属无法识别，暂停该功能并记录对应日志，先修正五元组匹配，不要改成无提示直连回退。
