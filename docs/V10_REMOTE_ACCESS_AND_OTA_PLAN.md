# V10 Architecture Plan: Anywhere-Network Remote Play (Mandatory Device Binding) & Android Online Self-Update (OTA)

## 1. Product Requirements
1. **Anywhere-Network Connectivity (LAN + VPN/Mesh + Public/DDNS)**:
   - Remove the LAN-only restriction so the phone can connect to the PC from **any network** (home Wi-Fi, 4G/5G cellular, office/hotel Wi-Fi, Tailscale/ZeroTier/WireGuard mesh VPN, or Public IP/DDNS).
   - **Mandatory Pairing Unchanged**: A phone MUST still be bound/paired first (120s one-time QR / pairing link → 256-bit `deviceToken` + Apollo client certificate/PIN). Unbound devices remain strictly rejected (`401 Unauthorized`), and PC management endpoints (`local`) remain strictly loopback-only.
2. **Android Online Self-Update (Auto + Manual OTA)**:
   - Support automatic background update checks (throttled & non-intrusive, with "Skip this version") AND manual 1-tap "检查更新" on the phone.
   - Support downloading, SHA-256 + package-identity verifying, and launching Android's native PackageInstaller via `FileProvider` + `REQUEST_INSTALL_PACKAGES`.
   - Zero-infrastructure primary update source built right into the bound PC Hub (`GET /api/v1/app/update/manifest` + `GET /api/v1/app/update/apk`, accessible over LAN, VPN, or Remote!), PLUS optional external HTTPS `updateFeedUrl` manifest fallback.

---

## 2. Shared Contract (`shared/schemas/pair-qr.schema.json`)
- Keep all `v: 1` fields intact (`v, hostId, hostName, ips, companionPort, apolloHttpPort, pairToken, expiresAt`) for full backward compatibility.
- Allow optional `endpoints` array in `PairQR` (and in `/pair/claim` + `/network/endpoints`):
  ```json
  {
    "address": "100.64.0.12 or home.example.com or 192.168.1.101",
    "companionPort": 19527,
    "apolloPort": 47989,
    "scheme": "http",
    "kind": "lan" | "vpn" | "remote"
  }
  ```
- Ordered strictly by latency preference: `lan` → `vpn` (Tailscale/ZeroTier/WireGuard `100.64.0.0/10` etc.) → `remote` (configured Public IP / DDNS).

---

## 3. Wave 1: PC Hub Remote Access, Security Rate Limiter & Built-In APK OTA Server

### 3.1 Multi-Network Remote Access Manager (`pc-hub/backend/src/network/remote.ts`)
- Persists `data/runtime/remote-network.json`:
  - `enabled: boolean` (default `true`)
  - `remoteHost: string` (optional validated public IPv4 or RFC-1123 DDNS/domain; rejects loopback `127.x`, `0.0.0.0`, `169.254.x`, multicast, whitespace, schemes, paths)
  - `remoteCompanionPort: number` (default `cfg.port`)
  - `remoteApolloPort: number` (default `47989`)
  - `remoteScheme: 'http' | 'https'` (default `'http'`)
  - `updateFeedUrl: string` (optional external `https://...` manifest URL)
- Auto-discovers host network interfaces cleanly classified into:
  - `lan`: RFC1918 private IPv4 (`192.168/16`, `10/8`, `172.16/12`, excluding virtual loopback/docker/link-local where obvious)
  - `vpn`: CGNAT `100.64.0.0/10` (Tailscale / EasyTier) or named VPN adapters (`Tailscale`, `ZeroTier`, `WireGuard`, `EasyTier`)
  - `remote`: user's configured `remoteHost`
- APIs:
  - `GET /api/v1/network/remote` (local): returns saved config + detected `endpoints` (`lan` / `vpn` / `remote`) + required ports guide (`TCP 19527`, `TCP 47984/47989/47990/48010`, `UDP 47998-48000/48010`).
  - `PUT /api/v1/network/remote` (local): validates & persists remote config atomically.
  - `GET /api/v1/network/endpoints` (shared device + local): returns `{ hostId, hostName, endpoints }` so already-bound phones auto-sync newly added VPN/DDNS addresses without re-pairing.
- Pairing integration (`pc-hub/backend/src/pairing/index.ts`):
  - `create()` includes `ips` (backward compatible, now allowing LAN + VPN IPv4s) AND `endpoints` (full ordered `lan` + `vpn` + `remote` list).
  - `claim()` returns `hostInfo.endpoints` and `apolloHost.endpoints` alongside `ips`.

### 3.2 Internet-Ready Auth Rate Limiter (`pc-hub/backend/src/middleware/auth.ts`)
- Add in-memory per-IP sliding-window rate limiting on `/api/v1/pair/claim` and failed Bearer authentication attempts (e.g., max 20 failures per 60s window per remote IP → `429 Too Many Requests`, loopback exempt or generous limit, bounded map size so memory cannot grow unbounded).
- Keep all `local`-only management endpoints strictly locked to `127.0.0.1 / ::1`.

### 3.3 Built-In Signed APK OTA Update Server (`pc-hub/backend/src/updates/index.ts`)
- Manages mobile OTA metadata & APK serving from:
  1. Explicit `data/runtime/updates/manifest.json` + APK in `data/runtime/updates/` (if placed there), OR
  2. Auto-detected freshly built APK in `android-client/app/build/outputs/apk/release/app-release.apk` or `android-client/app/build/outputs/apk/debug/app-debug.apk` (reading `versionCode`/`versionName` from `android-client/app/build.gradle` or `output-metadata.json` when available, computing cached SHA-256 & byte size by `mtimeMs + size` so zero re-hashing overhead!).
- Strict path confinement (`realpath` inside allowed update/build output dir, `.apk` extension only, max size 300 MB).
- APIs:
  - `GET /api/v1/app/update/manifest` (shared device + local): returns `{ available: boolean, versionCode, versionName, minSupportedCode, sha256, sizeBytes, releaseNotes, downloadPath: "/api/v1/app/update/apk", externalFeedUrl, publishedAt, source }`.
  - `GET /api/v1/app/update/apk` (shared device + local): streams the verified APK with `Content-Type: application/vnd.android.package-archive`, `Content-Length`, `X-Apk-Sha256`, `Cache-Control: no-store`.
  - `PUT /api/v1/app/update/config` (local): lets user edit `releaseNotes` and optional `externalFeedUrl` (strictly `https://` when non-empty) and refresh APK metadata.

### 3.4 Remote Firewall Helper & PC Hub Frontend (`scripts/setup-apollo.ps1`, `pc-hub/frontend/src/Pair.tsx`, `Diagnostics.tsx`)
- Add `-AllowRemoteNetwork` opt-in switch to `scripts/setup-apollo.ps1` (safe `-WhatIf` preview) to open Companion `19527` + Apollo ports on Private & Public profiles for cross-network access.
- Upgrade `Pair.tsx` (and/or `Diagnostics.tsx`) with:
  - **「跨网与远程连接」** panel: displays detected LAN & VPN (Tailscale/ZeroTier) addresses, editable 公网 IP / DDNS 域名 + 端口 + HTTP/HTTPS 协议表单, required port checklist, and QR code automatically embeds all reachable endpoints!
  - **「手机端在线升级 (OTA)」** panel: displays current hosted APK version / size / SHA-256 prefix, editable更新说明 & 可选云端 HTTPS 更新源, and「刷新安装包信息」button.

---

#### Wave 1 setup

- In PC Hub's pairing page, select **使用旧版局域网码** for Android builds that enforce the original v1 fields and LAN IPv4 addresses. Both QR versions share one 120-second, single-use token.
- Place a signed APK and a UTF-8 `manifest.json` in `data/runtime/updates/`. The manifest requires `apkFile` (the APK filename), `versionCode`, and `versionName`. It may include `minSupportedCode`, `releaseNotes`, and an ISO 8601 `publishedAt`. Without an explicit manifest, the Hub checks the release build first, then the debug build. The mobile installer verifies package identity and signing compatibility in Wave 2.
- Set the remote Companion scheme to HTTPS when an HTTPS proxy is already forwarding requests to PC Hub. Preserve the original public `Host` upstream and have the proxy set its own forwarding headers. The Hub uses the socket address for rate limiting, so connections from one proxy share a rate-limit bucket. Keep Apollo's administration port 47990 off public router forwards.
- Preview the optional Windows firewall rules with `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\setup-apollo.ps1 -AllowRemoteNetwork -WhatIf`. The switch applies to Windows Private and Public profiles. Routed access may also require router or VPN configuration.

## 4. Wave 2: Android Anywhere-Network Auto-Failover & In-App Self-Updater

### 4.1 Multi-Endpoint Validation, Persistence & Smart Auto-Failover
- **`EndpointValidator` (`QrPairParser.kt`)**:
  - Supports IPv4 (LAN, Tailscale/CGNAT `100.64.0.0/10`, public IPv4 — rejecting `0.0.0.0`, `127/8`, `169.254/16`, `224+`, `255.255.255.255`) and RFC-1123 domain/DDNS hostnames (rejecting `localhost`, control chars, whitespace, paths, schemes).
  - Parses both legacy `ips` QR payloads AND new `endpoints` payloads (backward compatible!).
- **`HostSession` & `DeviceCredentialStore.kt`**:
  - Extends `HostSession` with `endpoints: List<HostEndpoint>` + `activeEndpoint` while remaining 100% backward-compatible with existing encrypted `hub.bin` sessions in AndroidKeyStore.
  - Supports adding/editing a custom remote endpoint (`公网 IP / DDNS / Tailscale IP` + port + scheme) for an already-bound host directly on the phone without re-pairing!
- **`EndpointResolver` & `CompanionClient.kt` + `ArtemisBridge.kt`**:
  - Smart failover order: active endpoint → `lan` (fast 1.5s connect timeout) → `vpn` (2.5s) → `remote` (4.0s).
  - Verifies `health.hostId == session.hostId` before promoting any endpoint and sending `Bearer deviceToken`!
  - Refreshes `GET /api/v1/network/endpoints` when connected so new PC VPN/DDNS endpoints sync automatically to the phone.
  - Passes the resolved active `(address, apolloPort)` into `ArtemisBridge.stream()` so Moonlight/Apollo connects over LAN, VPN, or WAN automatically.
  - WAN-aware auto-bitrate cap: when `activeEndpoint.kind != LAN` and `autoBitrate == true`, automatically scales auto-bitrate to a smooth WAN-safe ceiling (e.g. `<= 35 Mbps`) while allowing manual override.
  - Displays live connection mode badge in `HomeActivity`: `局域网直连` / `异地组网 (VPN)` / `公网直连 (远程)`.

### 4.2 In-App Self-Updater (`AppUpdater.kt`, `UpdateDialog.kt`, `AndroidManifest.xml`, `build.gradle`)
- Add `REQUEST_INSTALL_PACKAGES` permission to `AndroidManifest.xml`; bump `versionCode` to `58`, `versionName` to `"20.3.0"`.
- **Automatic Check**: runs silently on `HomeActivity` startup (throttled every 6 hours, respects "跳过此版本").
- **Manual Check**: 1-tap **「检查更新」** button in `HomeActivity` (shows current version `v20.3.0 (58)` and instant status: `已是最新版本` / `发现新版本`).
- **Dual Source**: checks bound PC Hub `GET /api/v1/app/update/manifest` first; falls back to optional external HTTPS `externalFeedUrl` when configured (HTTPS-only enforced for external URLs!).
- **Safe Download & Install**:
  - Downloads APK to `cacheDir/updates/gameconnector-update.apk` with live progress % & cancel button.
  - Verifies exact byte length, streaming **SHA-256** digest match against manifest, and APK `packageName == BuildConfig.APPLICATION_ID` via `PackageManager.getPackageArchiveInfo` before launching install.
  - Guides user cleanly through `ACTION_MANAGE_UNKNOWN_APP_SOURCES` if `canRequestPackageInstalls()` is false, then launches `ACTION_VIEW` with `FileProvider.getUriForFile`.
  - Cleans stale cached APKs on startup.

---

## 5. Safety & Verification Red Lines
- NEVER modify `D:\Games\Longshot`, `Apollo\config\sunshine_state.json`, or live `Apollo\config\sunshine.conf` during development/tests.
- NEVER alter live Windows firewall rules or restart live PC Hub/Apollo or install APK during Codex waves.
- Clean local commits on `master` (not pushed), preserving repo git identity, with 100% green unit tests, typecheck, build, Electron smoke, and ARM64/v2 APK verification.
