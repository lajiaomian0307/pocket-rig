# PocketRig V14 跨网串流与虚拟屏回收

## Wave 1 · PC Hub 20.7.0

Windows 上，PC Hub 开始监听后启用自动回收，关闭前停止检查。只读探针向本机 `127.0.0.1:47989/serverinfo` 发出 GET 请求，超时 1.2 秒，响应上限 64 KiB。`SUNSHINE_SERVER_BUSY` 或正整数 `currentgame` 表示串流中。只有 `SUNSHINE_SERVER_FREE` 且 `currentgame` 为 0 或缺失才确认空闲。网络错误、非 200 响应、异常 XML 或状态不明均中断自动回收计时。

- **已登记会话**。启动阶段完成显示器挂接和窗口迁移后，每 4 秒检查 Apollo 和游戏进程，即使 SudoVDA 已自行设为主屏也继续检查。观察到串流或 20 秒启动期结束后，连续空闲满 12 秒才按断线处理，期间重连会取消计时。已确认游戏退出且 Apollo 空闲时可提前恢复。
- **无会话的遗留屏幕**。每 10 秒检查一次。连续两次确认 Apollo 空闲、虚拟屏与物理屏同时在线后，在显示操作队列内复查会话和串流状态。新启动、重连、探测失败或关闭服务都会取消回收。
- **恢复与诊断**。优先调用 `restore-single-physical`，失败则调用 `restore-physical-primary` 并允许一次重试。后者可能保留扩展屏，后台会继续检查。环境体检页显示自动回收状态及本次服务启动后的最近回收时间。`GET /api/v1/display/topology` 的可选 `autoReclaimedAt` 为 Unix 毫秒时间戳。游戏仍在运行或进程探测失败时保留配置备份，后续空闲检查再尝试恢复。

EasyTier 在 `--latency-first` 后增加 `--multi-thread --multi-thread-count 4`，让 UDP 视频、音频和控制流与加密、smoltcp 和路由任务并行处理。保持加密、[默认拒绝的 Forward ACL](V11_BUILTIN_P2P_PLAN.md) 和 UDP 端口白名单 `47998–48000`、`48010`，不启用 KCP 代理。双核心回环测试检查 HTTPS 证书指纹、明文 HTTP 拦截和进程退出。实际公网时延、吞吐及断线恢复需在真机验证。

## Wave 2 · Android 计划

1. 非局域网连接采用 1024 B MTU 和 `STREAM_CFG_REMOTE`，保持局域网现有参数。
2. 为直连和中继设计抑制缓冲膨胀的 WAN 码率曲线。根据持续的延迟增长、丢包和可用带宽预留余量，拥塞时快速降码率，稳定后缓慢恢复。保留用户选择的 `framePacing`。
3. 为 Android 内置 EasyTier 启用多线程。用真机对比 Wi-Fi、蜂窝直连与中继的负载时延、丢包、帧间隔和功耗，并覆盖短暂断网重连、强制结束应用和游戏延迟退出。
