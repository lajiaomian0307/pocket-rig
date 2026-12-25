# Game Connector

面向 Windows 11 与真我 GT8 Pro 的局域网串流控制面。PC Hub 管理发现、扫码授权、游戏、布局和环境诊断。音视频与实时输入由 Apollo 和 Moonlight 原生链路处理。阶段范围见 [蓝图](docs/BLUEPRINT.md)、[协议](docs/PROTOCOL.md) 和 [审核门禁](docs/REVIEW_GATES.md)。

## Windows 环境

在仓库根目录用 Windows PowerShell 5.1 运行。体检只读，默认解析 D:\Games\Longshot 目录下的同名快捷方式，可传 -TargetPath 指定其他目录或 .lnk。报告的 overall 汇总硬件与宿主状态，未安装 Apollo 会返回 error。防火墙仅检查专用网络显式入站允许规则，未做跨设备连通测试。

~~~powershell
powershell -ExecutionPolicy Bypass -File .\scripts\doctor-windows.ps1 -Json
.\scripts\setup-apollo.ps1
.\scripts\setup-android-toolchain.ps1 -WhatIf
~~~

### Apollo

默认仅检测并预览。安装来自 [Apollo 官方发布页](https://github.com/ClassicOldSong/Apollo/releases/latest)，安装包按 GitHub 资产摘要与大小校验。使用 -DownloadInstaller 下载到临时目录，追加 -LaunchInstaller 打开交互式安装程序。安装 SudoVDA，访问 https://127.0.0.1:47990 初始化管理员。若存在 Sunshine，先确认服务和端口冲突。

- -ApplyConfig 将 RTX 3060 Laptop、NVENC、HEVC Main10、动态分辨率与主屏配置写入 sunshine.conf，有改动时保留时间戳备份。可用 -ConfigDir 指定绝对路径。配置目录可能需要管理员权限。恢复时先停止 Apollo，复制对应 .bak 覆盖原文件再启动。
- -SaveCredential 在交互框输入 Apollo 账号，密码通过当前用户 Windows DPAPI 加密保存到 data/runtime/apollo.dpapi。请使用运行后端的同一用户，保持数据目录仅该用户可访问。
- -AllowFirewall 需管理员权限，仅在专用网络、本地子网创建或更新 GameConnector-LAN-TCP 和 GameConnector-LAN-UDP 规则。包含 TCP 47990 管理端口，请先确认网络可信。自定义 Companion 端口用 -Port。
- -HighPerformanceExe 指定现有本地 EXE，可仅为当前用户设置该游戏的 Windows 高性能显卡偏好。配置、凭据和防火墙操作均需显式参数。

### Android 隔离工具链

~~~powershell
.\scripts\setup-android-toolchain.ps1
. .\.toolchains\android\activate.ps1
~~~

脚本默认按 [Artemis moonlight-noir](https://github.com/ClassicOldSong/moonlight-android/blob/moonlight-noir/app/build.gradle) 使用 Temurin JDK 17、Android CLI 13114758、platform-tools、compileSdk 36、build-tools 36.0.0 和 NDK 27.0.12077973。可传 -Root、-CompileSdk、-BuildTools、-NdkVersion。下载使用 curl.exe，sdkmanager 支持 HTTP 类型 HTTPS_PROXY。默认交互审阅 Android 许可，确认接受全部许可后才可传 -AcceptLicenses。重复执行跳过已有组件。激活只影响当前 PowerShell 会话，关闭该窗口即恢复。不会设置系统或用户 JAVA_HOME。

## 共享契约

shared/schemas 使用 JSON Schema Draft 7。毫秒时间戳均为 Unix epoch。四个实体按协议命名，DevicePreset 的 examples 是三档 GT8 Pro 内置数据源。游戏目录导入记录实际选中的 lnk 或 exe，图标不可用时 iconPath 为 null。布局里位置和尺寸均为相对于屏幕安全区的比例。
