# PocketRig V11 内置 5G 穿透

## Wave 1 · PC Hub 20.4.0

- PC Hub 托管 EasyTier v2.7.2，每个主机生成独立房间。默认通过 `tcp://public.easytier.top:11010` 发现对端，优先建立低延迟路径。CGNAT 和防火墙会影响直连，中继可用性取决于所配置的节点。
- Windows 核心以 `--no-tun --use-smoltcp --latency-first` 启动，允许使用公共信令与中继节点。虚拟节点地址为 `10.126.126.1/24`，手机使用映射地址 `10.126.127.1`。PC Hub 先探测回环 HTTPS，再探测首个 LAN 地址。探测同时校验 `/api/v1/health` 的 `hostId` 与 TLS 证书 SHA-256，只有匹配当前实例才建立精确的单主机映射。
- 转发 TCP 端口为 Companion HTTPS、47984、47989、48010，UDP 为 47998–48000、48010。PC Hub 使用同一端口清单配置 EasyTier 端口白名单和默认拒绝的子网转发 ACL，覆盖映射地址访问。Apollo 管理端口 47990、Companion HTTP 管理端口 19527 和临时 RPC 端口均不发布。RPC 只绑定回环地址，状态查询有超时。
- 配对二维码保留 v1 格式，可附带 `p2p`、TLS 指纹和原有端点。仍可切换到原有 LAN 旧版二维码，两种码共享一次性配对令牌。现代二维码保留 2953 字节上限。有效令牌的配对请求可获得 `hostInfo.p2p`，已授权设备可从 `/api/v1/network/endpoints` 获取当前描述符。
- 配对页从 CLI 的 `connector` 查询节点连接状态，从 `peer` 查询 NAT 类型和对等数。`connector` 不可用时，从 `peer` 的中继记录推断连接状态。开关、中继编辑和密钥重置由本机桌面管理路由处理，并刷新二维码。找不到可执行文件或有效 HTTPS 目标时，PC Hub 和原有连接方式仍可使用。

## 安全模型

- `p2p.json` 原子写入运行数据目录，创建权限为 `0600`，Windows 上随应用数据目录 ACL 保护。房间名由 12 字节随机数生成，密钥为 32 字节随机数。重置会重新生成两者，停止旧子进程、作废已签发的配对令牌并启动新房间。设备可通过可信 LAN 重新获取描述符，也可再次扫码。
- 房间随机名称和密钥用于成员认证。`--relay-network-whitelist` 将本机的中继转发限制在本房间，TCP/UDP 白名单限定可访问的服务端口。公共节点可以参与信令与中继。设备吊销立即取消 Companion API 访问，若需撤销既有房间凭据，需重置 P2P 房间密钥。
- 二维码与设备令牌属于凭据。核心参数及核心、CLI 的原始输出不进入应用日志，设置和状态 API 不返回房间密钥。能读取同一用户进程命令行或数据目录的本机主体处于信任边界内。自定义中继使用严格的 URI、主机与端口校验，并由本机管理员选定。域名解析由 EasyTier 处理。
- Android 在隧道内验证扫码得到的 HTTPS DER 证书 SHA-256，再发送配对令牌和设备令牌。由于用户态映射可能从回环地址转发请求，HTTPS 监听器始终使用设备鉴权，即使连接来源是回环地址。局部管理权限只授予通过来源、Host 和 Origin 检查的本机桌面 HTTP 请求。

## 二进制引导与桌面打包

构建前运行 `powershell -ExecutionPolicy Bypass -File scripts/fetch-easytier.ps1 -Platform All`。也可使用 `-Platform Windows` 或 `-Platform Android`。提供 `-CacheDir` 可使用预下载归档，`-Force` 重新提取已验证文件。脚本固定 EasyTier v2.7.2 官方归档及解出文件的 SHA-256，归档先校验再按精确条目提取，已安装文件哈希相同则直接跳过。

Windows 核心、CLI 和两者加载时需要的 `Packet.dll` 位于 `pc-hub/vendor/easytier/`，桌面打包复制至 `resources/app-assets/vendor/easytier/`，后端按 `GC_ROOT_DIR` 定位。无 TUN 运行路径仅提取这三个 Windows 文件。开发环境可用 `GC_EASYTIER_BIN` 指定核心。Android 静态 arm64 ELF 核心位于 `android-client/app/src/main/jniLibs/arm64-v8a/libeasytier_core.so`。二进制由 Git 忽略。

上游版本、CLI 格式与转发策略见 [EasyTier v2.7.2](https://github.com/EasyTier/EasyTier/releases/tag/v2.7.2)、[该版本 CLI 源码](https://github.com/EasyTier/EasyTier/blob/v2.7.2/easytier/src/easytier-cli.rs) 和 [ACL 功能指南](https://easytier.cn/guide/config/acl.html)。

## Wave 2 · Android 接入计划

1. 扩展配对与端点解析，读取可选 `p2p` 字段，保留 v1 LAN、VPN 和手动远程连接。使用应用私有存储保存连接资料。
2. 从 Android 原生库目录启动已固定版本的 arm64 核心，用房间描述符加入网络。验证 Android 服务生命周期、核心进程退出清理、网络切换后的重连和虚拟地址分配。
3. 将 Companion HTTPS 和 Apollo TCP/UDP 交由隧道路由。按 LAN、可用隧道、配置的远程端点选择路径；在发送 Companion 凭据前校验 TLS 指纹。密钥变化后刷新描述符或引导重新扫码。
4. 验证真机扫码、5G CGNAT、有中继与无中继场景、从 Wi-Fi 切换至 5G、串流与输入、IP 和端口隔离、密钥更新、旧版二维码，以及应用关闭后子进程回收。

## 验收

- Wave 1 运行 PC Hub 的 `npm run typecheck`、`npm test`、`npm run build`、`npm run smoke:desktop`。后台测试覆盖禁用、缺二进制、主机探测、白名单、密钥旋转、二维码兼容、路由权限和描述符传播。
- 在具备引导后的 Windows 环境，设置 `GC_TEST_EASYTIER=1` 运行后端 `tests/p2p.test.ts`。两个隔离的 EasyTier 实例通过端口映射验证 HTTPS 健康检查的证书指纹和主机身份，同时确认明文 HTTP 被端口白名单阻断。关闭后检查两个子进程均已退出。比较保护文件的执行前后 SHA-256，并确认打包资源和 Git 忽略规则。
- Wave 2 使用真实 Android 设备与隔离的 Windows 实例完成蜂窝网络端到端验收。Wave 1 的 Windows 进程测试覆盖本机集成。
