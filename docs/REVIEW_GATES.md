# Game Connector — 架构师分阶段审核门禁 (`REVIEW_GATES.md`)

每个 Phase 由 Codex 完成编码后，必须通过以下全部硬性审核条款，才能解锁下一 Phase。

---

## Gate 0（仓库初始化与工具链底座）
- [ ] `E:\GAME CONNECTOR` 已初始化为干净的 Git 仓库且包含完整 `.gitignore`（排除 `node_modules`、`dist`、`build`、`.gradle`、`local.properties`、运行态 token/日志）。
- [ ] `shared/schemas/` 包含所有核心实体的 JSON Schema，并与 `docs/PROTOCOL.md` 一致。
- [ ] `scripts/doctor-windows.ps1` 在本机实跑返回合法 JSON，正确识别：RTX 3060 双显卡、`ViGEmBus = OK`、Apollo 当前未安装状态、以及 `D:\Games\Longshot\Longshot.lnk` 完整参数。
- [ ] `scripts/setup-apollo.ps1` 与 `scripts/setup-android-toolchain.ps1` 参数校验完整、幂等可执行、不破坏系统已有 Java 25 或环境变量。

## Gate 1（PC Hub 后端 Companion Server）
- [ ] TypeScript 严格模式编译通过（`npm run typecheck` 无报错）。
- [ ] Vitest 单元 + 集成测试全绿，覆盖：
  - `.lnk` 解析与图标提取（含 `Longshot.lnk` 实测路径用例）。
  - `pairToken` 120s 过期拒绝、一次性防重放拒绝、错误 token 拒绝、吊销设备立即失效。
  - `apps.json` 原子写入与备份机制，且保留用户非托管条目。
  - 虚拟手柄布局 CRUD 与 `updatedAt` 冲突检测。
- [ ] 安全审查：本地 UI 专属接口（`/pair/session`、`/games/import`、`/doctor/fix/*` 等）严格限制仅允许 `127.0.0.1` / `::1` 访问；不向手机端泄露 Apollo 凭据。

## Gate 2（PC Hub 前端与桌面托盘）
- [ ] `frontend` 构建与类型检查全绿；`desktop` Electron 启动无控制台致命报错。
- [ ] 实机联调通过：页面能展示真实 Doctor 体检结果、一键导入 `D:\Games\Longshot`、生成可扫描的配对二维码并带 120s 倒计时。
- [ ] 2560×1600 高 DPI 屏幕下布局整齐，无文字裁切、重叠或溢出。

## Gate 3（Android 内核集成与扫码互联）
- [ ] 隔离式 JDK 17 + Android SDK/NDK 环境就绪，`./gradlew assembleDebug` 在本机一次编译成功产出 APK。
- [ ] 零手打字闭环代码完整：mDNS 发现 + 扫码解析 QR + 自动 `pair/claim` + 自动 Apollo PIN 代理握手。
- [ ] 串流管线 100% 保持 Artemis 原生 `MediaCodec` + `SurfaceView` + `moonlight-common-c` 路径，不引入多余帧拷贝。
- [ ] 性能 HUD 浮窗支持折叠/展开，不拦截底层游戏触控事件。

## Gate 4（Android 双模操控与专业虚拟手柄编辑器）
- [ ] `InputModeArbiter` 单元测试通过：正确过滤非手柄 `InputDevice`，热插拔实体手柄自动切换虚拟覆盖层可见性。
- [ ] `VirtualGamepadStudio` 多指触控状态机测试通过：左摇杆 + 右触控视角 + 按钮/宏键并发按压无 `PointerId` 错乱或卡键。
- [ ] 布局归一化坐标 `[0.0, 1.0]` 与 PC Hub 协议 100% 互通，保存后能在 PC Hub 页面看到同步记录。
- [ ] 最终 `app-debug.apk` 编译通过无报错。

## Gate 5（端到端联调与 `Longshot` 真机验收）
- [ ] 本机 Apollo + SudoVDA + RTX 3060 NVENC 配置验证通过。
- [ ] 提供 APK 局域网下载入口 / ADB 一键安装脚本，完成 `Longshot` 实机联调验收清单。
