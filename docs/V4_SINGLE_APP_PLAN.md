# Game Connector V4 — PC 端「真·单一体软件」全权托管架构蓝图

> **核心目标**：彻底结束「`ApolloService` 独立系统服务 + `Game Connector` 桌面端」两个进程各跑各的割裂状态，让 **`Game Connector` 成为电脑上唯一的一个程序**——单图标启动、单托盘常驻、同开同关、零独立服务残留、零网页登录。

---

## 1. 托管进程树架构（`ManagedEngineSupervisor`）

```text
Game Connector Desktop (electron.exe — 唯一桌面窗口 & 唯一系统托盘)
  └── Companion Backend (node / ELECTRON_RUN_AS_NODE :19527)
        └── ManagedEngineSupervisor
              └── 内置串流引擎 (sunshine.exe — 静默无窗口托管子进程)
```

### 生命周期硬性规则
1. **同开**：启动 `Game Connector` 桌面端 → 后端启动 → `ManagedEngineSupervisor.start()`：
   - 优先探测内置目录（`E:\GAME CONNECTOR\Apollo\sunshine.exe`、`runtime/engine/sunshine.exe` 及标准目录）。
   - 若本机端口 `47990` **尚未被外部旧服务占用**（纯单一体模式）：
     - 若引擎尚未初始化凭据，自动静默调用 `--creds` 生成高熵随机内部凭据并存入 DPAPI（零网页、零手设密码）。
     - 自动确保 `hide_tray_controls = enabled`、`system_tray = disabled`（尽可能抑制引擎独立托盘干扰）、RTX 3060 NVENC + HEVC Main10 + `ensure_only_display` 推荐配置。
     - 直接拉起托管 `sunshine.exe` 子进程（`windowsHide: true`，传入 `SUNSHINE_TRAY=0`），并轮询等待本地 `127.0.0.1:47990` 就绪。
   - 若检测到旧版独立 `ApolloService` Windows 服务仍在运行：
     - 安全以 `external_service` 兼容态接入（不强杀管理员服务、不报端口冲突崩溃），并在 UI 明确提供一键切换为纯单一体模式的指引/脚本入口。
2. **可靠热重载（消灭非服务模式下 `/api/restart` 进程直接退出不自启的坑）**：
   - 在 `managed_child` 托管模式下，同步游戏库（`sync-apollo`）、切换电脑熄屏模式（`display-mode`）或点击「重启引擎」时，由 `ManagedEngineSupervisor.restart()` 优雅停止当前托管子进程并立即重新拉起等待 `47990` 恢复，100% 确定性不掉线！
3. **崩溃自愈**：
   - 托管子进程在非主动停机期间若异常退出，自动退避重启（1s → 3s → 5s，窗口内最多 3 次防死循环）。
4. **同关（零残留）**：
   - 用户在 `Game Connector` 托盘点「退出」时：`desktop` 通知 `backend` 停机 → `ManagedEngineSupervisor.stop()` 优雅关闭 `sunshine.exe`（发停机指令/信号等待 3s，超时强杀），确认引擎子进程已彻底退出后再退出 `backend` 与 `electron.exe`，**关闭后电脑后台零串流进程残留**！

---

## 2. 环境体检与脚本升级
1. **`scripts/doctor-windows.ps1`**：
   - 识别两种合法健康态：`单一体托管（进程运行且 TCP 47990=True）` 与 `旧版独立系统服务（ApolloService=Running）`；**不再因停用 `ApolloService` 而误报警告或错误**。
2. **`scripts/switch-to-single-app.ps1`**：
   - 一键将已装过独立 `ApolloService` 的电脑无缝转为纯单一体模式：停止 `ApolloService` 并将启动类型改为 `Manual`（或 `Disabled`），保留原有 `Apollo\config` 中的手机配对记录与 `Longshot` 配置 100% 不丢失，支持 `-WhatIf` 与 `-Json`。
3. **PC Hub 前端统一心智 (`Diagnostics.tsx` / 顶栏)**：
   - 状态接口 `GET /api/v1/apollo/status` 新增 `runtimeMode: 'managed_child' | 'external_service' | 'stopped' | 'not_installed'` 与 `enginePid: number | null`。
   - 界面统一展示 **「Game Connector 串流引擎 · 单一体托管运行中（同开同关）」**，当处于 `external_service` 时展示清晰的「切换为纯单一体模式」提示卡；顶部状态栏不再出现割裂的外部产品术语。
4. **退出保护与测试门禁（Gate V4）**：
   - 单元/集成测试覆盖：`ManagedEngineSupervisor` 启动/等待就绪/优雅停止/超时强杀/崩溃退避自愈/托管重载、`external_service` 兼容不冲突、`doctor-windows.ps1` 单一体模式判定、`switch-to-single-app.ps1 -WhatIf`、Electron 冒烟确认同开同关无残留进程。
