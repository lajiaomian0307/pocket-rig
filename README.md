# Game Connector

面向 Windows 11 与真我 GT8 Pro 的局域网串流控制面。PC Hub 管理发现、扫码授权、游戏、布局和环境诊断。音视频与实时输入由 Apollo 和 Moonlight 原生链路处理。阶段范围见 [蓝图](docs/BLUEPRINT.md)、[协议](docs/PROTOCOL.md) 和 [审核门禁](docs/REVIEW_GATES.md)。

## 运行 PC Hub

Windows 11、Node.js 22.12+、npm 10。在仓库根目录运行以下命令。npm workspaces 中包含 Fastify 后端、React + Vite + Tailwind CSS 前端和 Electron 主进程。

~~~powershell
Set-Location .\pc-hub
npm ci
npm run typecheck
npm test
npm run build
npm run desktop
~~~

桌面应用自带 Companion 子进程。重复启动会唤起已有窗口，关闭按钮隐藏窗口，右键托盘可打开、进入扫码配对或彻底退出。如果已有进程占用端口，桌面端会报告冲突。首次运行 Electron 需要下载其 Windows 二进制，校验值随锁定版本的 npm 包提供。构建后运行 npm run smoke:desktop 可在独立临时数据目录和空闲回环端口验证窗口、托盘、扫码页和子进程退出。

也可只运行 npm start，在本机打开 http://127.0.0.1:19527/ 。开发时分别运行 npm run dev 和 npm run dev:ui，后者默认监听 127.0.0.1:19528，将 /api 代理到 127.0.0.1:19527。请勿将 Vite 代理开放到局域网。浏览器无法从本机拖入的 File 读取绝对路径，可在弹窗中粘贴完整路径，Electron 支持原生文件或目录选择和拖放。

默认监听 0.0.0.0:19527，发布 _gameconnector._tcp.local.。独立服务通过 Ctrl+C 停止。首次体检会查询 Windows 设备和防火墙，后续 30 秒内复用结果。服务按协议使用 HTTP，扫码令牌和设备令牌在传输时可被网络观察者读取。仅在可信专用网络使用，禁止公网转发。单个数据目录只运行一个后端实例。

| 进程环境变量 | 默认值与用途 |
| --- | --- |
| GC_HOST / GC_PORT | 0.0.0.0 / 19527，本机 UI 使用 127.0.0.1 访问 |
| GC_HOST_NAME | 当前计算机名 |
| GC_MDNS | 设为 0 禁用广播，测试模式默认禁用 |
| GC_DATA_DIR | 仓库 data/runtime，存放主机 ID、设备哈希表、游戏库、布局和 DPAPI 文件。默认图标在 data/icons，覆盖目录时图标在指定目录下的 icons |
| GC_APOLLO_CONFIG_DIR | 自动探测 Program Files 和 LocalAppData 下的 Apollo\config。便携版或自定义安装请显式指定绝对目录 |

编译后在 pc-hub 执行 node backend/tests/smoke.mjs 可复现实机验收。脚本需要 D:\Games\Longshot\Longshot.lnk 和空闲的 19527 端口，使用隔离目录、回环监听、禁用广播，约两分钟后检查令牌已过期并停止子进程。常规 Vitest 在没有该快捷方式时会跳过实机用例。

## API 对接约定

基础路径 /api/v1。REST 权限按 [协议表](docs/PROTOCOL.md) 区分。本机权限检查 TCP 对端及 Host，不信任转发头。界面使用本机回环地址与同源代理。配对 PIN 即使从本机提交也必须携带设备 Bearer。以下是协议表未细化的请求和响应约定。

| 操作 | 调用方式 |
| --- | --- |
| 桌面状态 | 本机 GET /local/status 查看监听地址、数据目录与 Longshot 检测结果。POST /doctor/refresh 重新体检。POST /desktop/shortcut 在当前用户桌面幂等生成无黑框 `Game Connector.lnk` |
| 引擎托管 | 本机 POST /core/bootstrap 自动探测本地 Apollo 并零网页初始化高强度内部托管凭据（DPAPI 加密保存）、应用 NVIDIA NVENC 推荐配置并热重载；已有凭据时不覆盖原数据。本机 POST /apollo/restart 触发引擎热重载并轮询恢复。GET /apollo/status 返回 `{credentialsConfigured, configDir, managedReady, hasExistingState, binaryPath}`（绝不暴露凭据明文）。POST /apollo/credentials 支持手动绑定外部凭据 |
| 串流控制 | 已配对手机 Bearer 或本机 POST /stream/stop 调用 Apollo 关闭当前串流游戏与虚拟屏。GET /games/:gameId/status 探测已登记游戏进程及 Win32 主画面窗口（可见、非最小化且 ≥ 640×360），返回 `{gameId, running, windowReady, stage, checkedAt}` |
| 本地试跑 | 本机 POST /games/:gameId/launch-test 无请求体和查询参数。直接使用已登记的 Windows 程序、工作目录和原始参数，无命令解释器。试跑会实际启动程序，请只导入可信游戏，启动前核对参数 |
| 扫码 | POST /pair/session 返回 {qr, uri}，uri 是完整 gc://pair?d= 地址。刷新使上一会话失效。POST /pair/claim 返回 {deviceToken, hostInfo, apolloHost}，重新配对同一 deviceId 会替换旧令牌 |
| 游戏库 | POST /games/import 接收 {path}，支持绝对本地目录、lnk、exe。GET /games 返回 GameEntry 数组，每项额外带 iconUrl，获取 PNG 时也需授权。PATCH 按需传入 name、args、workingDir、launchMode、useVirtualDisplay、defaultLayoutId、apolloManaged、apolloAppName |
| 同步 | POST /games/sync-apollo 将当前启用托管的游戏写入 apps.json；有变更且已配置凭据时自动热重载 Apollo 并返回 `{changed, managed, backup, reloaded}`。DELETE /games/:gameId 追加 ?syncApollo=true 时同步更新并自动重载 |
| 布局 | GET /layouts 返回模板及自定义布局数组。GET /layouts/:gameId 可直接导出，未保存时 updatedAt 为 0。PUT 同路径提交完整 JSON 和上次读取的 updatedAt。409 后先重新获取并合并。DELETE 同路径可附 ?updatedAt=毫秒时间戳 校验版本并恢复模板 |
| 画质 | GET /presets/devices 返回三个 DevicePreset 的数组 |
| 修复 | POST /doctor/fix/install_apollo 返回官方安装指引。pin_nvidia_apollo 与 allow_firewall 只调用固定脚本参数，不会自动提权。防火墙操作可在管理员 PowerShell 单独执行 |

Apollo 代理按照 [v0.4.6 的登录和 PIN 处理](https://github.com/ClassicOldSong/Apollo/blob/v0.4.6/src/confighttp.cpp) 使用 /api/login 取得会话。自签名证书仅在固定的 127.0.0.1:47990 单次 HTTPS 请求中允许。托管应用格式参考 [Apollo 的应用加载器](https://github.com/ClassicOldSong/Apollo/blob/v0.4.6/src/process.cpp)，启动命令保留原始参数，默认使用 detached 数组。apps.json 修改前备份原始字节，恢复方法与 sunshine.conf 相同。

## Windows 环境

在仓库根目录用 Windows PowerShell 5.1 运行。体检只读，默认解析 D:\Games\Longshot 目录下的同名快捷方式，可传 -TargetPath 指定其他目录或 .lnk。报告的 overall 汇总硬件与宿主状态，未安装 Apollo 会返回 error。防火墙仅检查专用网络显式入站允许规则，未做跨设备连通测试。

~~~powershell
powershell -ExecutionPolicy Bypass -File .\scripts\doctor-windows.ps1 -Json
.\scripts\init-pc-environment.ps1 -WhatIf
.\scripts\create-desktop-shortcut.ps1 -WhatIf
.\scripts\setup-apollo.ps1
.\scripts\setup-android-toolchain.ps1 -WhatIf
~~~

### Apollo

默认仅检测并预览。安装来自 [Apollo 官方发布页](https://github.com/ClassicOldSong/Apollo/releases/latest)，安装包按 GitHub 资产摘要与大小校验。使用 -DownloadInstaller 下载到临时目录，追加 -LaunchInstaller 打开交互式安装程序。安装 SudoVDA，访问 https://127.0.0.1:47990 初始化管理员。若存在 Sunshine，先确认服务和端口冲突。

- -ApplyConfig 将 RTX 3060 Laptop、NVENC、HEVC Main10、动态分辨率与主屏配置写入 sunshine.conf，有改动时保留时间戳备份。可用 -ConfigDir 指定绝对路径。配置目录可能需要管理员权限。恢复时先停止 Apollo，复制对应 .bak 覆盖原文件再启动。
- -SaveCredential 在交互框输入 Apollo 账号，用户名和密码通过当前用户 Windows DPAPI 加密保存到 data/runtime/apollo.dpapi。请使用运行后端的同一用户，保持数据目录仅该用户可访问。
- -AllowFirewall 需管理员权限，仅在专用网络、本地子网创建或更新 GameConnector-LAN-TCP 和 GameConnector-LAN-UDP 规则。包含 TCP 47990 管理端口，请先确认网络可信。自定义 Companion 端口用 -Port。
- -HighPerformanceExe 指定现有本地 EXE，可仅为当前用户设置该游戏的 Windows 高性能显卡偏好。配置、凭据和防火墙操作均需显式参数。

### Android 隔离工具链

~~~powershell
.\scripts\setup-android-toolchain.ps1
. .\.toolchains\android\activate.ps1
~~~

脚本默认按 [Artemis moonlight-noir](https://github.com/ClassicOldSong/moonlight-android/blob/moonlight-noir/app/build.gradle) 使用 Temurin JDK 17、Android CLI 13114758、platform-tools、compileSdk 36、build-tools 36.0.0 和 NDK 27.0.12077973。可传 -Root、-CompileSdk、-BuildTools、-NdkVersion。下载使用 curl.exe，sdkmanager 支持 HTTP 类型 HTTPS_PROXY。默认交互审阅 Android 许可，确认接受全部许可后才可传 -AcceptLicenses。重复执行跳过已有组件。激活只影响当前 PowerShell 会话，关闭该窗口即恢复。不会设置系统或用户 JAVA_HOME。

### Android 客户端

源码、提交号和许可证见 [android-client/UPSTREAM.md](android-client/UPSTREAM.md)。Game Connector 使用独立应用 ID com.gameconnector.android，单一非 Root 调试包，支持 Android 7.0 及以上的 arm64-v8a 和 x86_64 设备。AGP 8.13 默认还会在隔离 SDK 中安装 Build Tools 35.0.0。使用项目默认工具链时在仓库根目录运行以下命令。

~~~powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\android-gradle.ps1 testDebugUnitTest
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\android-gradle.ps1 assembleDebug
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\verify-android-apk.ps1
~~~

构建脚本用临时盘符避开 ndk-build 的空格限制，调用仓库内 Gradle Wrapper 后释放盘符。首次构建需要联网获取 Gradle、Google Maven、Maven Central 和 JitPack 依赖。测试使用 Robolectric API 33，缓存位于隔离的 Gradle 目录。APK 在 android-client/app/build/outputs/apk/debug/app-debug.apk，调试签名文件由 Android 工具在 .toolchains/android/user 下生成。换用其他密钥可能无法覆盖原安装。

1. 电脑启动 PC Hub，在环境体检页绑定已初始化的 Apollo，导入并同步游戏。手机和电脑接入同一个可信的专用网络。
2. 在手机主页点「扫码配对」，扫描 PC Hub 手机配对页的 120 秒二维码。扫码完全离线，也可手动粘贴链接或原始 JSON。发现列表仅展示附近电脑，设备令牌仅发给扫码确认的电脑。
3. PC Hub 授权成功后，客户端用 Android Keystore 加密保存设备令牌，然后自动提交 Apollo PIN。若 Apollo 未运行或其管理员账号未绑定，修复后点「重试绑定 Apollo」。电脑 IP 改变或设备授权被吊销时重新扫码。
4. 真我 GT8 Pro 默认使用 144 FPS 竞技档，其他设备默认 60 FPS。切换档位后点游戏卡片，按 Apollo 应用名连接并沿用游戏的虚拟屏选项。画质只对本次串流生效。HDR、实际刷新率和手势排除区域受系统与硬件能力限制。
5. 点击左上角 FPS 徽章查看解码时间、网络 RTT、观测到的视频块中 FEC 恢复前缺失的数据包比例、视频码流速率和编码格式。点击再次收起。主页底部可进入 Artemis 高级设置。

## 共享契约

shared/schemas 使用 JSON Schema Draft 7。毫秒时间戳均为 Unix epoch。四个实体按协议命名，DevicePreset 的 examples 是三档 GT8 Pro 内置数据源。游戏目录导入记录实际选中的 lnk 或 exe，图标不可用时 iconPath 为 null。布局里位置和尺寸均为相对于屏幕安全区的比例。
