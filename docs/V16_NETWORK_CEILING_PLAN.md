# PocketRig V16 跨网串流方案

Wave 1 交付 PC Hub `20.9.0`，兼容 Android `20.8.0`。Wave 2 计划交付 Android `20.9.0`（`versionCode 67`）。本次只实现 PC 端。

| 能力 | Wave 1 · PC Hub | Wave 2 · Android 计划 |
| --- | --- | --- |
| 原生公网 IPv6 零隧道直连 | 默认 HTTPS 通配监听支持双栈。IPv6 不可用时退回 IPv4，停止发布 IPv6。HTTP 保留原监听地址。 | 从已配对同步读取 `ipv6Endpoints`，用带方括号的 IPv6 URL 验证主机身份和证书指纹，探测 Apollo 可达性，成功后直连。 |
| 多通道无缝重连 | 同时保留局域网、VPN、公网 HTTPS 与 EasyTier 通道，沿用断线后 15 秒的虚拟屏回收宽限期。 | 切网或断线后并行探测候选通道，优先恢复已有游戏会话，取消落选请求。主动退出时停止重连。 |
| Apollo 跨网防突发编码 | 新增 `wan_stable`，NVENC P2、HEVC、四分之一分辨率双遍、空间 AQ 关闭、VBV 增量 0、帧内刷新开启、FEC 30%。三个 LAN 预设恢复 FEC 20% 与关闭帧内刷新，兼容旧配置。 | 结合丢包、负载时延和帧间隔调整 WAN 码率，为纠错预留带宽，保留局域网参数。 |
| Apollo 双栈与 UPnP | 仅本机可通过 `/api/v1/apollo/network-mode` 分别设置 `address_family` 和 `upnp`。加锁备份、原子写入，变更后尝试重载运行中的引擎。 | 以实际探测结果决定连接路径，映射失败或没有 IPv6 时回退到可用通道。 |
| EasyTier 与自建中继 | 物理 LAN IPv4 绑定时加 `--bind-device true`，通配回退时省略。默认开启 `--enable-kcp-proxy` 加速 TCP，UDP 视频不变。可选 `--derp-map` 只接受不含凭据的 HTTPS 地址。Docker 和 Linux 单文件命令仅使用房间名配置转发白名单。 | 复用已配对节点池，验证直连、私有中继和受限网络回退。中继无需获取房间密钥。 |
| 智能 P2P 预热与串流中路由刷新 | 已配对设备可重复读取网络端点、探测延迟和链路遥测，获取最新网卡地址和 P2P 描述。 | 跨网时提前预热 P2P，串流中按网络变化刷新候选路径。稳定播放时避免频繁切换，断线时优先复用已验证通道。 |

## 兼容与验收

- 配对 QR、认领响应及旧 `endpoints` 保持原格式。仅 `/api/v1/network/endpoints` 和本机 `/api/v1/network/remote` 通过独立的 `ipv6Endpoints` 发布最多四个物理网卡全局单播地址。发布要求开启 `ipv6DirectEnabled`（默认开）、Apollo 双栈、通配 HTTPS 与证书指纹。检测到地址不代表外网可达。
- 网络选项缺失时按关闭处理。UPnP 需用户主动启用，PC Hub 不代改防火墙、代理或路由器设置。重载未确认时提示用户在空闲期重载。保留 EasyTier 端口白名单与默认拒绝的转发 ACL。
- Wave 1 在临时目录验证新旧配置、备份与并发写入，测试双栈回退和旧版 QR。真实双核回环须通过 HTTPS 指纹、明文拦截和进程退出检查。运行全量测试、构建和桌面冒烟，核对三份受保护配置哈希。
- Wave 2 需真机验证 Wi-Fi / 蜂窝切换、IPv6 前缀变化、UDP 受限、中继故障与恢复，记录重连时间、丢包、帧间隔和功耗。验证旧 PC 未返回新字段时仍可串流。

EasyTier 部署参考[官方安装说明](https://www.easytier.cn/guide/installation.html)及[配置选项](https://www.easytier.cn/guide/network/configurations.html)。
