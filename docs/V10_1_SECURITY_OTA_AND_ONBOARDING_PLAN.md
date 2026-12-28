# V10.1 Architecture Plan: Pinned TLS Remote Security, Real GitHub Release OTA & Clean-Windows Onboarding

## 1. Goals (Version `20.3.1` / Android `versionCode 59`)
Directly close the 3 highest-ROI real-world gaps found in our V10 joint audit:
1. **Eliminate plaintext HTTP on public/remote control plane**: add native PC Hub self-signed ECDSA TLS listener with SHA-256 certificate pinning carried in the 120s pairing QR & `/network/endpoints`, enforcing HTTPS for public `REMOTE` endpoints while keeping local UI, LAN, and WireGuard-encrypted VPN seamless.
2. **Make Android OTA actually work against GitHub Releases**: allow bounded HTTPS-only redirect following (max 5 hops, zero token forwarding, SSRF-safe hosts) for external update manifests & APKs, ship a default official GitHub Release `manifest.json` feed for clean installs, and verify downloaded APK `longVersionCode > current` + signing certificate match before launching PackageInstaller.
3. **Smooth clean-Windows first-run experience**: add a non-blocking 3-step guided onboarding wizard in PC Hub (`安装 Apollo + SudoVDA` via verified `setup-apollo.ps1 -DownloadInstaller -LaunchInstaller` → `一键初始化引擎` → `导入游戏与扫码配对`), plus a read-only desktop "检查更新" link in Settings/About.

---

## 2. Shared Contract (`shared/schemas/pair-qr.schema.json`)
- Keep all `v: 1` fields intact for full backward compatibility.
- Add optional `tlsCertSha256` (`^[0-9a-f]{64}$`) to `PairQR`, `/pair/claim` `hostInfo`, and `/network/endpoints`.

---

## 3. Wave 1: PC Hub TLS Listener, Default Official OTA Feed, First-Run Wizard & Packaging Bump (`20.3.1`)

### 3.1 Native ECDSA TLS Identity & Dual Listener (`pc-hub/backend/src/network/tls.ts`, `config/index.ts`, `server.ts`, `app.ts`)
- Generate once (persisted in `data/runtime/tls/cert.pem` & `key.pem`, mode `0600`) a P-256 ECDSA self-signed X.509v3 certificate using pure Node.js `node:crypto` (no external `openssl` binary required!), computing its lowercase 64-hex DER SHA-256 fingerprint (`tlsCertSha256`).
- Config adds `tlsPort` (env `GC_TLS_PORT`, default `port + 1` = `19528`, `0` disables TLS listener in isolated/test runs).
- `server.ts` starts:
  1. Existing HTTP Fastify listener on `cfg.host:cfg.port` (`19527`) for Electron loopback UI & LAN/VPN compatibility.
  2. Secondary HTTPS Fastify listener (`https: { key, cert }`) on `cfg.host:cfg.tlsPort` (`19528`) when `cfg.tlsPort > 0`, sharing the exact same app state (`pairing`, `games`, `layouts`, `remote`, `updates`, `display`, `telemetry`, `supervisor`) with `local`-only routes still strictly loopback-only!
- `remote.ts`:
  - Default `remoteScheme` to `'https'` and `remoteCompanionPort` to `cfg.tlsPort || cfg.port + 1` (`19528`).
  - Reject plaintext `http` for public `remoteHost` unless an explicit opt-in or reverse-proxy HTTPS is configured (default & recommended = `https` on `19528` or Tailscale/ZeroTier VPN).
  - Expose `tlsCertSha256` and `tlsPort` in `GET /api/v1/network/remote`, `GET /api/v1/network/endpoints`, `POST /api/v1/pair/session`, and `POST /api/v1/pair/claim`.
- `scripts/setup-apollo.ps1 -AllowRemoteNetwork`: open both Companion HTTP (`$Port`) and TLS (`$TlsPort`, default `$Port + 1`) TCP ports alongside Apollo ports.

### 3.2 Default Official OTA Feed & Desktop Update Check (`pc-hub/backend/src/updates/index.ts`, `app.ts`, `Diagnostics.tsx`)
- Define `DEFAULT_EXTERNAL_FEED_URL = 'https://github.com/lajiaomian0307/pocket-rig/releases/latest/download/manifest.json'`.
- When `update-config.json` has no custom `externalFeedUrl` (and hasn't explicitly disabled it), `GET /api/v1/app/update/manifest` includes `externalFeedUrl: DEFAULT_EXTERNAL_FEED_URL` so clean Windows NSIS installs immediately give paired Android phones a working cloud OTA source!
- Add local-only `GET /api/v1/desktop/update-check` fetching `https://api.github.com/repos/lajiaomian0307/pocket-rig/releases/latest` (4s timeout, cached 10m, safe error fallback) returning `{ currentVersion: '20.3.1', latestVersion, hasUpdate, releaseUrl }` for the Settings/About page.

### 3.3 Clean-Windows 3-Step Guided Onboarding Wizard (`pc-hub/backend/src/app.ts`, `pc-hub/frontend/src/`)
- Add local-only `POST /api/v1/apollo/install` (strictly local loopback, single-flight lock so duplicate clicks return `409`): invokes `setup-apollo.ps1 -DownloadInstaller -LaunchInstaller` (reusing its audited SHA-256 + byte-size verifier!) without touching any existing Apollo installation or pairing!
- Add a sleek, dismissible **「PocketRig 快速上手向导」** component shown when Apollo is not installed or not yet initialized (and reopenable from Diagnostics):
  1. 安装 Apollo + SudoVDA（一键下载校验并拉起官方安装程序 + 打开官网备用按钮）
  2. 一键自动初始化串流引擎（`POST /api/v1/core/bootstrap`）
  3. 扫描游戏库 & 打开手机扫码配对
- Bump `pc-hub/desktop/package.json` version to `20.3.1` (so `npm run dist:win` produces `PocketRig-Setup-v20.3.1-x64.exe`).

---

## 4. Wave 2: Android GitHub-Compatible OTA, Signer/Version Check & Pinned HTTPS Companion (`20.3.1` / `59`)

### 4.1 Pinned HTTPS & Public Remote Encryption Enforcement (`QrPairParser.kt`, `HostEndpoint.kt`, `DeviceCredentialStore.kt`, `CompanionClient.kt`)
- Parse optional `tlsCertSha256` (64-hex) in `PairQR`, `/pair/claim`, `/network/endpoints`, and persist in `HostSession` / `DeviceCredentialStore` (`hub.bin`, 100% backward-compatible with older `hub.bin` lacking `tlsCertSha256`).
- Enforce `endpoint.kind != EndpointKind.REMOTE || endpoint.scheme == "https"` in `HostEndpoint` / `CompanionClient` (public internet endpoints MUST use HTTPS; LAN and WireGuard-encrypted VPN may use HTTP or HTTPS).
- Build a dedicated pinned `SSLSocketFactory` + `X509TrustManager` + `HostnameVerifier` in `CompanionClient` when `session.tlsCertSha256 != null`:
  - First validates against standard Android system CAs (for reverse-proxy Let's Encrypt HTTPS);
  - If self-signed / untrusted by system CA, checks leaf cert DER SHA-256 against `session.tlsCertSha256` using constant-time byte comparison (`MessageDigest.isEqual`) — trusting ONLY that exact pinned host certificate and rejecting all others!

### 4.2 Real GitHub Release OTA & Strict Pre-Install Verification (`AppUpdater.kt`, `build.gradle`)
- Bump `android-client/app/build.gradle`: `versionName "20.3.1"`, `versionCode = 59`.
- Set built-in fallback `DEFAULT_EXTERNAL_FEED_URL = "https://github.com/lajiaomian0307/pocket-rig/releases/latest/download/manifest.json"` so even an offline-PC phone can manually/automatically check GitHub Releases!
- Upgrade `OkHttpUpdateTransport` for **unauthenticated external HTTPS requests ONLY**:
  - Manually follow HTTP `301/302/303/307/308` redirects up to **5 hops**.
  - On EVERY hop: enforce `url.isHttps`, no userinfo, valid non-LAN/non-VPN/non-loopback public host (preventing SSRF into private networks!), and ZERO `Authorization`/`Cookie` headers!
  - Keep `CompanionClient` (which sends `Bearer deviceToken`) strictly `followRedirects(false)`.
- Upgrade `AppUpdater` pre-install archive verifier (`verifyArchive(apkFile)`):
  - Verify `archiveInfo.packageName == BuildConfig.APPLICATION_ID`
  - Verify `archiveInfo.longVersionCode > currentVersionCode` (using `PackageInfoCompat.getLongVersionCode`)
  - Verify APK signing certificate SHA-256 matches the currently installed app's signing certificate SHA-256 (`GET_SIGNING_CERTIFICATES` on API 28+ / `GET_SIGNATURES` fallback), failing with a clear Chinese message and deleting the file on mismatch!

---

## 5. Safety & Verification Red Lines
- NEVER modify `D:\Games\Longshot`, `Apollo\config\sunshine_state.json`, or live `Apollo\config\sunshine.conf`.
- NEVER run the Apollo installer interactively or modify real firewall rules or push to GitHub during Codex waves.
- All tests green across PC Hub (`typecheck`, `test`, `build`, `smoke:desktop`) and Android (`testDebugUnitTest`, `assembleDebug`, `verify-android-apk.ps1`), plus clean local commits on `master`.
