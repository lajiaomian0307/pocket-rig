# Game Connector Android 源码来源

2026-12-26 固化上游工作树，原始 Android 应用版本为 20.2.6。以下目录已包含所列版本的源码和版权声明。仓库不依赖嵌套的 Git 工作树，原有 .gitmodules 仅记录来源。

| 目录 | 上游与分支 | 固定提交 | 许可证 |
| --- | --- | --- | --- |
| 本目录 | [ClassicOldSong/moonlight-android](https://github.com/ClassicOldSong/moonlight-android)，moonlight-noir | c5cf27f4dc822db0e863c4691e7a70c74bea977a | [GPLv3](LICENSE.txt) |
| app/src/main/jni/moonlight-core/moonlight-common-c | [ClassicOldSong/moonlight-common-c](https://github.com/ClassicOldSong/moonlight-common-c)，master | c999436858471dfefa7617af3b7dc03ec1644ce4 | [GPLv3](app/src/main/jni/moonlight-core/moonlight-common-c/LICENSE.txt) |
| 上一行目录中的 enet | [cgutman/enet](https://github.com/cgutman/enet)，上游子模块指定的独立提交 | 115a10baa1d7f291ff5b870765610fd3b4a6e43c | [MIT](app/src/main/jni/moonlight-core/moonlight-common-c/enet/LICENSE) |

本目录为 Game Connector 修改版，沿用 GPLv3。其他第三方组件保留各自的许可证和版权声明。分发修改版 APK 时须同时履行 GPL 对应源码、构建脚本、修改说明和许可证的提供义务。原版功能说明保留在 [README.md](README.md)。

## 2026-12-26 修改记录

- 保留 com.limelight 命名空间和全部上游源码，改为独立应用 ID、非 Root 的 64 位通用包。最低 API 24，编译 API 36，Java 和 Kotlin 字节码目标为 11。构建步骤见[项目说明](../README.md)。
- com.gameconnector 目录新增局域网发现、扫码、受保护的设备授权、Artemis 自动配对、主页和画质、显示适配及性能浮窗。AndroidManifest.xml 使用新入口和相机可选权限，保留原始设置。
- NvHTTP 增加仅用于自动 PIN 的有界等待和请求事件通知，隐藏调试日志中的请求参数和响应正文。保留 PairingManager 的证书交换逻辑。
- Game 与 MediaCodecDecoderRenderer 接入串流会话参数、显示提示和每秒一次的统计。moonlight-common-c/src/RtpVideoQueue.c 在已有 FEC 块计数清零前累加统计，通过 simplejni.c 和 MoonBridge 读取。未改变解包、纠错、解码、渲染或音频路径。
- 修订四份上游 Robolectric 测试的应用上下文、主题和按钮类型，保留所有原测试，新增 Game Connector 测试。
