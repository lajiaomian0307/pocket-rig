# Game Connector — 控制面协议与数据契约规范 (`PROTOCOL.md`)

> 本文档定义 **PC Hub Companion Server（默认端口 `19527`）** 与 **Android 客户端** 之间的控制面通信协议、配对安全流程以及共享数据结构。  
> **注意**：音视频流与实时手柄输入不经过本协议，直接走 Apollo ↔ `moonlight-common-c` 原生加密 UDP 通道。

---

## 1. 局域网自动发现（mDNS / DNS-SD）

- **服务类型**：`_gameconnector._tcp.local.`
- **默认端口**：`19527`（可通过配置修改）
- **TXT 记录字段**：
  - `v=1`（协议版本）
  - `hostId=<uuid>`（PC Hub 唯一实例 ID）
  - `name=<hostname>`（电脑显示名称）
  - `apolloPort=47989`（Apollo HTTPS/HTTP 串流入口端口）
  - `pairedCount=<int>`

---

## 2. 安全模型与零打字扫码配对流程

### 2.1 二维码内容格式（QR Payload）
二维码编码紧凑 JSON（或 `gc://pair?d=<base64url(json)>`），有效期严格为 **120 秒** 且 **单次使用即销毁**：

```json
{
  "v": 1,
  "hostId": "8f2d1c44-9a1b-4c6e-a0e1-77b21f8a92c0",
  "hostName": "LEGION-PC",
  "ips": ["192.168.1.105"],
  "companionPort": 19527,
  "apolloHttpPort": 47989,
  "pairToken": "<32字节随机hex>",
  "expiresAt": 1798223000000
}
```

### 2.2 端到端自动配对时序

```mermaid
sequenceDiagram
    participant PC as PC Hub (Companion :19527)
    participant AP as Apollo Host (:47990 / :47989)
    participant PH as Android Client

    PC->>PC: 生成一次性 pairToken (TTL 120s) 并展示二维码
    PH->>PH: 扫描二维码解析 ips / companionPort / pairToken
    PH->>PC: POST /api/v1/pair/claim { pairToken, deviceId, deviceName, model }
    PC->>PC: 校验 token 未过期且未使用，销毁 pairToken，签发长期 deviceToken
    PC-->>PH: 200 { deviceToken, hostInfo, apolloHost }

    Note over PH,AP: 自动化 Apollo 原生配对（无需手输 PIN）
    PH->>AP: 发起原生 Moonlight Pairing（手机本地生成 4 位 PIN，如 "4829"）
    PH->>PC: POST /api/v1/pair/apollo-pin (Bearer deviceToken) { pin: "4829", deviceName }
    PC->>AP: POST https://127.0.0.1:47990/api/pin { pin: "4829", name: deviceName }
    AP-->>PC: 200 { status: true }
    AP-->>PH: 原生证书交换完成，配对成功
    PC-->>PH: 200 { apolloPaired: true }
```

### 2.3 鉴权规范
- 除 `GET /api/v1/health` 与 `POST /api/v1/pair/claim` 外，所有局域网请求必须携带：
  `Authorization: Bearer <deviceToken>`
- `deviceToken` 仅在 PC 端以 SHA-256 哈希形式落盘，支持在 PC Hub UI 一键吊销单台手机权限。
- Apollo 管理员凭据仅保存在 PC 本机受保护配置中，**严禁在任何接口响应中返回给手机端**。

---

## 3. Companion REST API 清单

基础路径：`/api/v1`

| 方法 | 路径 | 鉴权 | 说明 |
| :--- | :--- | :---: | :--- |
| `GET` | `/health` | 无 | 返回服务状态、`hostId`、`hostName`、版本 |
| `POST` | `/pair/session` | 仅本机 UI | 创建 120s 一次性配对会话与 QR 载荷 |
| `POST` | `/pair/claim` | `pairToken` | 手机扫码换取长期 `deviceToken` |
| `POST` | `/pair/apollo-pin` | `Bearer` | 手机提交本地生成的 4 位 PIN，由 PC 代理提交给 Apollo |
| `GET` | `/devices` | 仅本机 UI | 查看已配对手机列表 |
| `DELETE` | `/devices/:deviceId` | 仅本机 UI | 吊销指定手机访问权限 |
| `GET` | `/doctor` | `Bearer`/本机 | 返回 GPU、ViGEmBus、Apollo、SudoVDA、防火墙诊断报告 |
| `POST` | `/doctor/fix/:actionId` | 仅本机 UI | 执行受控修复动作（如同步推荐 NVENC 配置、放行防火墙） |
| `GET` | `/games` | `Bearer`/本机 | 获取游戏库列表（含封面 URL、Apollo 映射状态、默认布局 ID） |
| `POST` | `/games/import` | 仅本机 UI | 导入 `.lnk` / `.exe` / 目录（自动解析快捷方式与图标） |
| `PATCH` | `/games/:gameId` | 仅本机 UI | 编辑游戏名称、启动参数、工作目录、虚拟屏开关 |
| `DELETE` | `/games/:gameId` | 仅本机 UI | 从游戏库移除并可选从 Apollo 同步移除 |
| `POST` | `/games/sync-apollo` | 仅本机 UI | 原子同步托管游戏到 Apollo `apps.json` |
| `GET` | `/games/:gameId/icon` | `Bearer`/本机 | 返回提取的游戏 PNG 图标 |
| `GET` | `/layouts` | `Bearer`/本机 | 获取所有虚拟手柄布局（含系统内置与用户自定义） |
| `GET` | `/layouts/:gameId` | `Bearer`/本机 | 获取指定游戏绑定的虚拟手柄布局（无则返回默认模板） |
| `PUT` | `/layouts/:gameId` | `Bearer`/本机 | 保存/更新指定游戏的虚拟手柄布局（带 `updatedAt` 冲突检测） |

---

## 4. 核心数据模型（JSON 约定）

### 4.1 `GameEntry`（游戏条目）
```json
{
  "id": "game_longshot_01",
  "name": "Longshot",
  "sourceType": "lnk",
  "sourcePath": "D:\\Games\\Longshot\\Longshot.lnk",
  "executable": "D:\\Games\\Longshot\\LongshotLauncher.exe",
  "args": "--play D:\\Games\\Longshot\\Longshot\\data\\versions\\bf7a28c824f93611 --profile D:\\Games\\Longshot\\Longshot\\data\\profiles\\default --launcher-home D:\\Games\\Longshot\\Longshot\\data",
  "workingDir": "D:\\Games\\Longshot",
  "iconPath": "data/icons/game_longshot_01.png",
  "apolloAppName": "Longshot",
  "apolloManaged": true,
  "useVirtualDisplay": true,
  "launchMode": "detached",
  "defaultLayoutId": "preset_longshot_default",
  "createdAt": 1798222800000,
  "updatedAt": 1798222800000
}
```

### 4.2 `ControllerLayoutProfile`（虚拟手柄布局方案）
所有坐标与尺寸均使用 **归一化比例 `[0.0, 1.0]`**（相对屏幕安全区宽高），确保在不同分辨率/挖孔屏手机上自动等比适配：

```json
{
  "layoutId": "preset_longshot_default",
  "gameId": "game_longshot_01",
  "name": "Longshot 默认布局",
  "version": 1,
  "updatedAt": 1798222800000,
  "settings": {
    "globalOpacity": 0.65,
    "autoHideOnPhysicalGamepad": true,
    "hapticFeedback": true,
    "leftStickDeadzone": 0.12,
    "rightStickDeadzone": 0.10,
    "touchLookSensitivity": 1.35
  },
  "controls": [
    {
      "id": "ctrl_ls",
      "type": "JOYSTICK",
      "binding": "LEFT_STICK",
      "pressBinding": "L3",
      "x": 0.14,
      "y": 0.72,
      "radius": 0.11,
      "floating": true,
      "opacity": 0.7
    },
    {
      "id": "ctrl_look",
      "type": "TOUCH_LOOK_PAD",
      "binding": "RIGHT_STICK",
      "x": 0.52,
      "y": 0.12,
      "width": 0.46,
      "height": 0.76,
      "sensitivity": 1.4
    },
    {
      "id": "ctrl_btn_a",
      "type": "BUTTON",
      "label": "A",
      "binding": "A",
      "x": 0.86,
      "y": 0.78,
      "radius": 0.055,
      "mode": "MOMENTARY"
    },
    {
      "id": "ctrl_macro_ult",
      "type": "MACRO_BUTTON",
      "label": "L+R",
      "bindings": ["LB", "RB"],
      "x": 0.76,
      "y": 0.56,
      "radius": 0.048
    }
  ]
}
```

### 4.3 `DoctorReport`（环境体检报告）
```json
{
  "checkedAt": 1798222800000,
  "overall": "warn",
  "checks": [
    {
      "id": "gpu_nvenc",
      "title": "NVIDIA 独显与 NVENC 硬编",
      "status": "ok",
      "summary": "检测到 NVIDIA GeForce RTX 3060 Laptop GPU（双显卡环境，建议锁定独显）",
      "fixActionId": "pin_nvidia_apollo"
    },
    {
      "id": "vigembus",
      "title": "ViGEmBus 虚拟手柄驱动",
      "status": "ok",
      "summary": "Nefarius Virtual Gamepad Emulation Bus 已就绪"
    },
    {
      "id": "apollo_host",
      "title": "Apollo 串流内核与 SudoVDA",
      "status": "error",
      "summary": "未检测到 Apollo 服务，请一键安装",
      "fixActionId": "install_apollo"
    }
  ]
}
```
