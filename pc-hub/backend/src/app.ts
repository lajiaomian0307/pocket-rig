import { ExtendedDisplayGuard } from './display/topology.js'
import Fastify from 'fastify'
import { existsSync, readFileSync } from 'node:fs'
import { createServer as createHttpsServer } from 'node:https'
import { join } from 'node:path'
import {
  bootstrapCore,
  findApolloBinary,
  hasExistingApolloState,
  type ApolloStatusInfo,
  type BootstrapExec,
} from './apollo/bootstrap.js'
import { apolloClient, type ApolloClient } from './apollo/client.js'
import {
  checkProcessElevated,
  inspectApolloDevices,
  inspectVirtualDisplayLog,
  sanitizeApolloStateDevices,
} from './apollo/isolation.js'
import { ManagedEngineSupervisor } from './apollo/supervisor.js'
import { encodingProfiles, readApolloNetworkMode, readEncodingProfile, type EncodingProfile } from './apollo/encoding.js'
import { config, type Config } from './config/index.js'
import { ajv, ApiError, powershell } from './core.js'
import { installUI } from './ui.js'
import { launchGame } from './games/launch.js'
import { createGameStatusChecker, type GameFocusResult, type GameStatus } from './games/status.js'
import { discovery, lanIPs } from './discovery/index.js'
import { Doctor } from './doctor/index.js'
import { GameConfigAdapterRegistry, type StreamRenderTarget } from './games/adapters/index.js'
import { Games, type Edit, type GameEntry } from './games/index.js'
import { createGameScanner, markImported, type GameCandidate } from './games/scanner.js'
import { Telemetry } from './telemetry/index.js'
import { devicePresets, Layouts } from './layouts/index.js'
import { installAuth } from './middleware/auth.js'
import { P2pNetwork, type P2pService } from './network/p2p.js'
import { RemoteNetwork } from './network/remote.js'
import { loadOrCreateTlsIdentity } from './network/tls.js'
import { Pairing, type Claim } from './pairing/index.js'
import { DESKTOP_VERSION, DesktopUpdates, Updates } from './updates/index.js'

interface Dependencies {
  displayRunner?: typeof powershell
  displayWatchdog?: boolean
  encodingRunner?: typeof powershell
  gameScanner?: ReturnType<typeof createGameScanner>
  gpuProbe?: (signal: AbortSignal) => Promise<string>
  cfg?: Config
  now?: () => number
  ips?: () => string[]
  networkInterfaces?: ConstructorParameters<typeof RemoteNetwork>[1]
  p2p?: P2pService
  p2pEnabled?: boolean
  androidDir?: string
  supervisor?: ManagedEngineSupervisor
  apollo?: ApolloClient
  apolloRoots?: string[]
  bootstrapExec?: BootstrapExec
  installApollo?: () => Promise<void>
  desktopUpdateFetcher?: typeof fetch
  closeGame?: (game: GameEntry) => Promise<boolean>
  focusGame?: (game: GameEntry) => Promise<GameFocusResult>
  gameStatus?: (game: GameEntry, opts?: { focus?: boolean }) => Promise<GameStatus>
  isElevated?: () => boolean | Promise<boolean>
  createShortcut?: () => Promise<{ shortcutPath: string; created: boolean }>
  doctor?: Pick<Doctor, 'report' | 'fix'> & { invalidate?: () => void }
  games?: Games
  launch?: typeof launchGame
  frontend?: string
}

const text = { type: 'string', minLength: 1, maxLength: 256, pattern: '^[^\\u0000-\\u001f]+$' }
const path = { ...text, maxLength: 32767 }
const id = { ...text, pattern: '^[A-Za-z0-9_-]+$', maxLength: 100 }
const bool = { type: 'boolean' }
function object(properties: object, required = Object.keys(properties)) {
  return { type: 'object', additionalProperties: false, required, properties }
}
const gameParams = object({ gameId: id })
const isRelayProbe = ajv.compile<{ relayPeers?: unknown[] }>(object({ relayPeers: { type: 'array' } }, []))
const renderProperties = {
  gameId: id, width: { type: 'integer', minimum: 640, maximum: 3840, multipleOf: 2 },
  height: { type: 'integer', minimum: 360, maximum: 2160, multipleOf: 2 },
  fps: { type: 'integer', minimum: 30, maximum: 240 },
}
const isPrepare = ajv.compile<StreamRenderTarget & { gameId: string }>(object(renderProperties))
const isRepairTarget = ajv.compile<StreamRenderTarget & { gameId?: string }>(
  object(renderProperties, ['width', 'height', 'fps']))
const isStop = ajv.compile<{ gameId?: string }>(object({ gameId: id }, []))
const isDisplay = ajv.compile<{ mode: 'virtual_only' | 'keep_physical' }>(
  object({ mode: { enum: ['virtual_only', 'keep_physical'] } }))
const isEmptyBody = ajv.compile<Record<string, never>>(object({}))
const isClaim = ajv.compile<Claim>(object({
  pairToken: { type: 'string', maxLength: 128 }, deviceId: text, deviceName: text, model: text,
}))
const isPin = ajv.compile<{ pin: string; deviceName: string }>(object({
  pin: { type: 'string', pattern: '^[0-9]{4}$' }, deviceName: text,
}))
const isImport = ajv.compile<{ path: string }>(object({ path }))
const isBatch = ajv.compile<{ paths: string[]; syncApollo?: boolean }>(object({
  paths: { type: 'array', minItems: 1, maxItems: 300, uniqueItems: true, items: path }, syncApollo: bool,
}, ['paths']))
const isEncoding = ajv.compile<{ profile: EncodingProfile }>(object({ profile: { enum: encodingProfiles } }))
const isNetworkMode = ajv.compile<Partial<ReturnType<typeof readApolloNetworkMode>>>({
  ...object({ ipv6Enabled: bool, upnpEnabled: bool }, []), minProperties: 1,
})
const isCredentials = ajv.compile<{ username: string; password: string }>(
  object({ username: text, password: { type: 'string', minLength: 1, maxLength: 4096 } }))
const isEdit = ajv.compile<Edit>({
  ...object({
    name: text, apolloAppName: text, workingDir: path, args: { ...path, minLength: 0, pattern: '^[^\\u0000\\r\\n]*$' },
    adaptGameConfig: bool, useVirtualDisplay: bool, apolloManaged: bool, defaultLayoutId: id, launchMode: { enum: ['detached', 'cmd'] },
  }, []), minProperties: 1,
})

const local = { config: { access: 'local' } } as const
const shared = { config: { access: 'shared' } } as const
const open = { config: { access: 'public' } } as const
const perGame = { ...shared, schema: { params: gameParams } }
type GameRequest = { Params: { gameId: string } }

function assertNoParams(body: unknown, query: unknown) {
  if ((body !== undefined && !isEmptyBody(body)) || Object.keys((query ?? {}) as object).length) {
    throw new ApiError(400, 'unexpected_parameters')
  }
}

export function buildApp(deps: Dependencies = {}) {
  const cfg = deps.cfg ?? config()
  const now = deps.now ?? Date.now
  const app = Fastify({
    logger: false, trustProxy: false, bodyLimit: 256 * 1024, exposeHeadRoutes: false,
    ajv: { customOptions: { removeAdditional: false, coerceTypes: false } },
  })
  const ips = deps.ips ?? lanIPs
  const interfaces = deps.networkInterfaces ?? (deps.ips && (() => ({
    Ethernet: ips().map(address => ({ address, family: 'IPv4', internal: false })),
  })))
  const tls = cfg.tlsPort > 0 ? loadOrCreateTlsIdentity(cfg.dataDir) : undefined
  const https = tls && createHttpsServer({ key: tls.keyPem, cert: tls.certPem }, (req, res) => app.routing(req, res))
  let httpListening = false
  let p2pStarting = false
  function startP2p() {
    if (!httpListening || (https && !https.listening) || p2pStarting) return
    p2pStarting = true
    void p2p.start().catch(() => undefined)
  }
  let ipv4Fallback = false
  async function listenTls() {
    if (!https) return
    await app.ready()
    const bind = (dualStack: boolean) => new Promise<void>((resolve, reject) => {
      const failed = (error: unknown) => {
        https.off('listening', ready)
        https.off('error', failed)
        reject(error)
      }
      const ready = () => {
        https.off('error', failed)
        resolve()
      }
      https.once('error', failed).once('listening', ready)
      try {
        if (dualStack) https.listen({ port: cfg.tlsPort, host: '::', ipv6Only: false })
        else https.listen(cfg.tlsPort, cfg.host)
      } catch (error) { failed(error) }
    })
    const dualStack = cfg.host === '0.0.0.0'
    try { await bind(dualStack) }
    catch (error) {
      const code = (error as NodeJS.ErrnoException).code
      if (!dualStack || !code || !['EADDRNOTAVAIL', 'EAFNOSUPPORT', 'EINVAL'].includes(code)) throw error
      ipv4Fallback = true
      await bind(false)
    }
    startP2p()
  }
  const remote = new RemoteNetwork(cfg, interfaces, tls?.sha256, () => !ipv4Fallback)
  const p2p: P2pService = deps.p2p ?? new P2pNetwork({
    dataDir: cfg.dataDir, hostId: (): string => pairing.hostId, httpPort: cfg.port, tlsPort: cfg.tlsPort,
    ...(tls && { tlsCertSha256: tls.sha256 }), ...(interfaces && { interfaces }), ips,
    active: deps.p2pEnabled ?? process.env.NODE_ENV !== 'test',
  })
  const pairing = new Pairing(cfg, now, () => remote.endpoints(), remote.tlsInfo, () => p2p.descriptor())
  const updates = new Updates(cfg.dataDir, () => remote.read().updateFeedUrl, deps.androidDir)
  const desktopUpdates = new DesktopUpdates(deps.desktopUpdateFetcher, now)
  const apollo = deps.apollo ?? apolloClient(cfg.dataDir)
  const games = deps.games ?? new Games(cfg.dataDir, cfg.apolloDir)
  const probe = createGameStatusChecker(now)
  const statusChecker = deps.gameStatus ?? probe
  const adapters = new GameConfigAdapterRegistry(cfg.dataDir, () => games.list(), statusChecker)
  let active: { id: string; expires: number } | undefined
  const clearActive = (id?: string) => {
    if (!id || active?.id === id) {
      active = undefined
      telemetry.invalidate()
    }
  }
  const watchdogEnabled = deps.displayWatchdog ?? (process.platform === 'win32' && process.env.NODE_ENV !== 'test')
  const isStreamBusy = watchdogEnabled || deps.apollo ? apollo.isStreamBusy?.bind(apollo) : undefined
  const display = new ExtendedDisplayGuard(deps.displayRunner, statusChecker, id => {
    clearActive(id)
    // A disconnected phone does not imply a stopped game. Recheck before writing any backup.
    return adapters.restoreAllPending()
  }, {
    ...(isStreamBusy && { isStreamBusy }),
    onOrphanReclaim: () => {
      clearActive()
      return adapters.restoreAllPending()
    },
    onIdle: () => adapters.restoreAllPending(),
  })
  const telemetry = new Telemetry({
    display: () => display.read(), profile: () => readEncodingProfile(cfg.apolloDir), now,
    p2pLink: async () => p2p.linkQuality?.() ?? null,
    ...(deps.gpuProbe ? { gpu: deps.gpuProbe } : {}),
    activeGame: () => {
      const game = active && active.expires >= now() && games.list().find(g => g.id === active?.id)
      return game ? { id: game.id, name: game.name } : null
    },
  })
  const scanner = deps.gameScanner ?? createGameScanner()
  let scanPending: Promise<GameCandidate[]> | undefined
  let discoveryCache: { rows: GameCandidate[]; expires: number } | undefined
  function discover(force = false) {
    if (!force && discoveryCache && discoveryCache.expires >= now())
      return Promise.resolve(markImported(discoveryCache.rows, games.list()))
    return scanPending ??= scanner(games.list()).then(rows => {
      discoveryCache = { rows, expires: now() + 300_000 }
      return markImported(rows, games.list())
    }).finally(() => { scanPending = undefined })
  }
  function displayMode() {
    const file = join(cfg.apolloDir, 'sunshine.conf')
    const content = existsSync(file) ? readFileSync(file, 'utf8') : ''
    const rawValue = /^[ \t]*dd_configuration_option[ \t]*=[ \t]*([^\s#]+)/im.exec(content)?.[1] ?? null
    return { mode: rawValue?.toLowerCase() === 'ensure_only_display' ? 'virtual_only' : 'keep_physical', rawValue }
  }
  const closeGame = deps.closeGame ?? probe.closeGame
  const focusGame = deps.focusGame ?? probe.focusGame
  const checkElevated = deps.isElevated ?? checkProcessElevated
  const layouts = new Layouts(cfg.dataDir, id => games.list().find(g => g.id === id)?.defaultLayoutId)
  const doctor = deps.doctor ?? new Doctor(cfg)
  const mdns = discovery(cfg, pairing.hostId, ips)
  const publish = () => mdns.publish(pairing.list().length)
  installAuth(app, pairing, now)
  installUI(app, deps.frontend)
  const credentialFile = join(cfg.dataDir, 'apollo.dpapi')
  let saving = false
  let installing = false
  const apolloBinary = () => findApolloBinary(cfg.apolloDir, deps.apolloRoots)
  const installApollo = deps.installApollo ?? (async () => {
    await powershell('setup-apollo.ps1', { GC_APOLLO_CONFIG_DIR: cfg.apolloDir, GC_DATA_DIR: cfg.dataDir },
      ['-DownloadInstaller', '-LaunchInstaller'], undefined, undefined, 0)
  })
  const initialize = () => bootstrapCore({
    apollo, apolloDir: cfg.apolloDir, credentialFile, apolloRoots: deps.apolloRoots, exec: deps.bootstrapExec,
  })
  const supervisor = deps.supervisor ?? new ManagedEngineSupervisor({
    managedEngine: cfg.managedEngine,
    binaryPath: apolloBinary,
    confPath: join(cfg.apolloDir, 'sunshine.conf'),
    gracefulQuit: () => (apollo.quit && (deps.apollo !== undefined || existsSync(credentialFile)))
      ? apollo.quit()
      : Promise.resolve(false),
    externalRestart: async () => {
      if (!apollo.restart) throw new ApiError(502, 'apollo_unreachable')
      return apollo.restart()
    },
    isServiceRunning: async () => process.platform === 'win32' &&
      await powershell('windows-bridge.ps1', {}, ['service-running']) === 'True',
    bootstrap: async () => {
      if (!existsSync(credentialFile) && !hasExistingApolloState(cfg.apolloDir)) {
        if (saving) throw new ApiError(409, 'save_in_progress')
        saving = true
        try { await initialize() } finally { saving = false }
      }
      await powershell('windows-bridge.ps1', { GC_APOLLO_CONFIG_DIR: cfg.apolloDir }, ['hide-tray'])
    },
  })
  const canReload = () => cfg.managedEngine || existsSync(credentialFile)
  let configUpdate: Promise<unknown> = Promise.resolve()
  function updateApollo<T>(action: () => Promise<T>) {
    const update = configUpdate.then(action)
    configUpdate = update.catch(() => undefined)
    return update
  }
  let verifiedState: boolean | undefined

  app.setErrorHandler((err, _req, reply) => {
    if (err instanceof ApiError) return reply.code(err.statusCode).send({ error: err.message })
    const status = (err as { statusCode?: number }).statusCode ?? 500
    if (status >= 400 && status < 500) return reply.code(status).send({ error: 'invalid_request' })
    return reply.code(500).send({ error: 'internal_error' })
  })
  let recovery = Promise.resolve()
  let startup: Promise<boolean> | undefined
  app.addHook('onListen', async () => {
    httpListening = true
    startP2p()
    publish()
    if (watchdogEnabled) display.startWatchdog()
    recovery = (async () => {
      if (watchdogEnabled && isStreamBusy && await isStreamBusy() !== false) return
      await adapters.restoreAllPending()
    })().catch(() => undefined)
    startup = supervisor.start().catch(() => false)
    await startup
    void doctor.report().catch(() => undefined)
  })
  app.addHook('preClose', async () => {
    await display.close()
    await p2p.close()
    if (https?.listening) await new Promise<void>(resolve => https.close(() => resolve()))
    if (doctor instanceof Doctor) doctor.stop()
    await supervisor.close()
  })
  app.addHook('onClose', async () => mdns.close())

  app.register(async api => {
    api.get('/health', open, async () => ({
      status: 'ok', hostId: pairing.hostId, hostName: cfg.hostName, version: DESKTOP_VERSION,
    }))
    api.get('/network/ping', shared, async () => ({ ok: true, serverTimeMs: now() }))
    api.get('/network/remote', local, async () => remote.status())
    api.put('/network/remote', local, async req => remote.save(req.body))
    api.get('/network/p2p', local, async () => p2p.status())
    api.post('/network/p2p/probe', local, async req => {
      const body = req.body === undefined ? {} : req.body
      if (!isRelayProbe(body) || Object.keys(req.query as object).length) throw new ApiError(400, 'invalid_p2p_config')
      if (!p2p.probeRelays) throw new ApiError(503, 'p2p_unavailable')
      return p2p.probeRelays(body.relayPeers)
    })
    api.put('/network/p2p', local, async req => {
      if (Object.keys(req.query as object).length) throw new ApiError(400, 'unexpected_parameters')
      const status = await p2p.save(req.body)
      telemetry.invalidate()
      return status
    })
    api.post('/network/p2p/rotate', local, async req => {
      assertNoParams(req.body, req.query)
      pairing.invalidateSession()
      const status = await p2p.rotate()
      telemetry.invalidate()
      pairing.invalidateSession()
      return status
    })
    api.get('/network/endpoints', shared, async req => ({
      hostId: pairing.hostId, hostName: cfg.hostName, endpoints: remote.endpoints(), ...remote.tlsInfo,
      ipv6Endpoints: remote.ipv6Endpoints(undefined, readApolloNetworkMode(cfg.apolloDir).ipv6Enabled),
      ...(pairing.authorized(req.headers.authorization) && { p2p: p2p.descriptor() }),
    }))
    api.get('/app/update/manifest', shared, async () => updates.manifest())
    api.get('/app/update/apk', shared, async (_req, reply) => {
      const apk = await updates.download()
      return reply.type('application/vnd.android.package-archive')
        .header('Content-Length', apk.sizeBytes)
        .header('X-Apk-Sha256', apk.sha256)
        .send(apk.stream)
    })
    api.put('/app/update/config', local, async req => updates.save(req.body))
    api.get('/desktop/update-check', local, async () => desktopUpdates.check())
    api.get('/host/telemetry', shared, async () => telemetry.read())
    api.post('/pair/session', local, async () => pairing.create())
    api.post('/pair/claim', { config: { access: 'public', pairClaim: true } }, async req => {
      if (!isClaim(req.body)) throw new ApiError(400, 'invalid_claim')
      const result = pairing.claim(req.body)
      publish()
      return { ...result, ...remote.tlsInfo }
    })
    api.post('/pair/apollo-pin', { config: { access: 'device' } }, async req => {
      if (!isPin(req.body)) throw new ApiError(400, 'invalid_pin')
      const { pin, deviceName } = req.body
      try {
        if (await apollo.pin(pin, deviceName)) return { apolloPaired: true }
      } catch { /* do not propagate credentials, upstream response or request */ }
      throw new ApiError(502, 'apollo_pairing_failed')
    })
    api.get('/devices', local, async () => pairing.list())
    api.delete<{ Params: { deviceId: string } }>('/devices/:deviceId', local, async (req, reply) => {
      pairing.revoke(req.params.deviceId)
      publish()
      return reply.code(204).send()
    })

    api.get('/local/status', local, async () => ({
      ips: ips(), port: cfg.port, host: cfg.host, dataDir: cfg.dataDir, mdns: cfg.mdns,
      longshot: existsSync('D:\\Games\\Longshot\\Longshot.lnk'),
    }))
    api.get('/apollo/status', local, async (): Promise<ApolloStatusInfo> => {
      await startup
      const credentialsConfigured = existsSync(credentialFile)
      const binaryPath = apolloBinary()
      const hasExistingState = hasExistingApolloState(cfg.apolloDir)
      const managedReady = credentialsConfigured && (verifiedState ?? (binaryPath !== null || hasExistingState))
      const elevated = Boolean(await checkElevated())
      const { virtualDisplayApiAvailable, lastVirtualDisplayError } = inspectVirtualDisplayLog(cfg.apolloDir)
      const nonAsciiDevices = inspectApolloDevices(cfg.apolloDir)
      return {
        credentialsConfigured,
        configDir: cfg.apolloDir,
        managedReady,
        hasExistingState,
        binaryPath, runtimeMode: supervisor.runtimeMode, enginePid: supervisor.enginePid,
        elevated,
        virtualDisplayApiAvailable,
        lastVirtualDisplayError,
        nonAsciiDevices,
      }
    })
    api.post('/apollo/install', local, async req => {
      assertNoParams(req.body, req.query)
      if (installing) throw new ApiError(409, 'apollo_install_in_progress')
      if (apolloBinary() || hasExistingApolloState(cfg.apolloDir)) throw new ApiError(409, 'apollo_already_installed')
      installing = true
      try { await installApollo() }
      catch { throw new ApiError(502, 'apollo_install_failed') }
      finally { installing = false }
      return { installed: Boolean(apolloBinary()) }
    })
    api.post('/apollo/sanitize-devices', local, async req => {
      assertNoParams(req.body, req.query)
      const wasManagedChild = supervisor.runtimeMode === 'managed_child'
      const needsFix = inspectApolloDevices(cfg.apolloDir).length > 0
      if (wasManagedChild && needsFix) {
        await supervisor.stop().catch(() => undefined)
      }
      const res = sanitizeApolloStateDevices(cfg.apolloDir)
      let reloaded = false
      if (wasManagedChild && needsFix) {
        reloaded = await supervisor.start().catch(() => false)
      } else if (res.changed && canReload()) {
        reloaded = await supervisor.restart().catch(() => false)
      }
      if (reloaded) doctor.invalidate?.()
      return { ...res, reloaded }
    })
    api.post('/apollo/credentials', local, async req => {
      if (!isCredentials(req.body) || !req.body.username.trim()) throw new ApiError(400, 'invalid_credentials')
      if (saving) throw new ApiError(409, 'save_in_progress')
      saving = true
      try {
        await powershell('windows-bridge.ps1', { GC_INPUT_FILE: credentialFile },
          ['save-credential'], JSON.stringify(req.body))
        try {
          if (await apollo.verify?.(req.body)) {
            verifiedState = true
            return { saved: true, verified: true }
          }
          verifiedState = false
          return { saved: true, verified: false, reason: apollo.verify ? 'login_failed' : 'apollo_unreachable' }
        } catch {
          verifiedState = false
          return { saved: true, verified: false, reason: 'apollo_unreachable' }
        }
      } finally { saving = false }
    })
    api.post('/core/bootstrap', local, async req => {
      assertNoParams(req.body, req.query)
      if (saving) throw new ApiError(409, 'save_in_progress')
      saving = true
      try {
        const { result, verified } = await initialize()
        if (result.mode === 'managed' && result.initialized) {
          const ready = await supervisor.restart().catch(() => false)
          if (ready) doctor.invalidate?.()
          if (!ready) return { ...result, ready: false, reason: 'apollo_unreachable' }
        }
        if (verified !== undefined) verifiedState = verified
        return result
      } finally { saving = false }
    })
    api.post('/apollo/restart', local, async req => {
      assertNoParams(req.body, req.query)
      try {
        const restarted = await supervisor.restart()
        if (restarted) doctor.invalidate?.()
        return { restarted }
      } catch {
        throw new ApiError(502, 'apollo_unreachable')
      }
    })
    api.get('/apollo/display-mode', local, async () => ({ ...displayMode(), ...display.watchdogStatus }))
    api.get('/apollo/network-mode', local, async () => readApolloNetworkMode(cfg.apolloDir))
    api.post('/apollo/network-mode', local, async req => {
      assertNoParams(undefined, req.query)
      if (!isNetworkMode(req.body)) throw new ApiError(400, 'invalid_network_mode')
      const { ipv6Enabled, upnpEnabled } = req.body
      return updateApollo(async () => {
        let changed: boolean
        try {
          const raw = await (deps.encodingRunner ?? powershell)('windows-bridge.ps1', {
            GC_APOLLO_CONFIG_DIR: cfg.apolloDir,
            GC_ADDRESS_FAMILY: ipv6Enabled === undefined ? '' : ipv6Enabled ? 'both' : 'ipv4',
            GC_UPNP: upnpEnabled === undefined ? '' : upnpEnabled ? 'enabled' : 'disabled',
          }, ['set-network-mode'])
          changed = JSON.parse(raw).changed === true
        } catch { throw new ApiError(502, 'network_mode_failed') }
        const reloaded = changed && await supervisor.reload().catch(() => false)
        if (changed) doctor.invalidate?.()
        return { ...readApolloNetworkMode(cfg.apolloDir), changed, reloaded }
      })
    })
    api.get('/apollo/encoding-profile', local, async () => ({ profile: readEncodingProfile(cfg.apolloDir) }))
    api.post('/apollo/encoding-profile', local, async req => {
      assertNoParams(undefined, req.query)
      if (!isEncoding(req.body)) throw new ApiError(400, 'invalid_encoding_profile')
      const { profile } = req.body
      return updateApollo(async () => {
        let changed: boolean
        try {
          const raw = await (deps.encodingRunner ?? powershell)('windows-bridge.ps1',
            { GC_APOLLO_CONFIG_DIR: cfg.apolloDir, GC_ENCODING_PROFILE: profile }, ['set-encoding-profile'])
          changed = JSON.parse(raw).changed === true
        } catch { throw new ApiError(502, 'encoding_profile_failed') }
        if (changed) telemetry.invalidate()
        const reloaded = changed && await supervisor.reload().catch(() => false)
        return { profile, changed, reloaded }
      })
    })
    api.get('/display/topology', shared, async () => display.read())
    api.post('/display/restore', local, async req => {
      assertNoParams(req.body, req.query)
      try { return await display.restoreSinglePhysical() }
      finally { telemetry.invalidate() }
    })
    api.post('/display/ensure-isolated', shared, async req => {
      assertNoParams(undefined, req.query)
      const body = req.body === undefined ? {} : req.body
      if (!isRepairTarget(body) && !isStop(body)) throw new ApiError(400, 'invalid_render_target')
      if (displayMode().mode === 'virtual_only') throw new ApiError(409, 'virtual_only')
      const game = games.list().find(g => g.id === body.gameId)
      if (body.gameId && !game) throw new ApiError(404, 'unknown_game')
      return display.repair(game, isRepairTarget(body) ? body : undefined)
    })
    api.post('/apollo/display-mode', local, async req => {
      assertNoParams(undefined, req.query)
      if (!isDisplay(req.body)) throw new ApiError(400, 'invalid_display_mode')
      const { mode } = req.body
      const result = await powershell('windows-bridge.ps1',
        { GC_APOLLO_CONFIG_DIR: cfg.apolloDir, GC_DISPLAY_MODE: mode }, ['set-display-mode'])
      const changed = JSON.parse(result).changed === true
      const reloaded = changed && canReload()
        ? await supervisor.restart().catch(() => false) : false
      return { mode, changed, reloaded }
    })
    api.post('/stream/prepare', shared, async req => {
      if (!isPrepare(req.body)) throw new ApiError(400, 'invalid_render_target')
      await recovery
      const { gameId, ...target } = req.body
      const game = games.list().find(g => g.id === gameId)
      if (!game) throw new ApiError(404, 'unknown_game')
      await display.start(game, target, displayMode().mode === 'keep_physical')
      const result = await adapters.prepareForStream(game, target)
      games.recordPlay(game.id, now())
      active = { id: game.id, expires: now() + 60_000 }
      telemetry.invalidate()
      return { ok: true, ...result }
    })
    api.post<GameRequest>('/games/:gameId/restore-config', { ...perGame, ...local }, async req => {
      assertNoParams(req.body, req.query)
      if (!games.list().some(g => g.id === req.params.gameId)) throw new ApiError(404, 'unknown_game')
      return adapters.restoreForGame(req.params.gameId)
    })
    api.post('/stream/stop', shared, async req => {
      assertNoParams(undefined, req.query)
      const body = req.body === undefined ? {} : req.body
      if (!isStop(body)) throw new ApiError(400, 'unexpected_parameters')
      const game = body.gameId && games.list().find(entry => entry.id === body.gameId)
      if (body.gameId && !game) throw new ApiError(404, 'unknown_game')
      await display.stop()
      clearActive(body.gameId)
      if (!apollo.closeApp) throw new ApiError(502, 'apollo_unreachable')
      try {
        const stopped = await apollo.closeApp()
        const gameClosed = game ? await closeGame(game).catch(() => false) : false
        if (game && gameClosed) await adapters.restoreForGame(game.id).catch(() => undefined)
        else await adapters.restoreAllPending().catch(() => undefined)
        return { stopped, gameClosed }
      } catch {
        throw new ApiError(502, 'apollo_unreachable')
      }
    })
    api.post('/desktop/shortcut', local, async req => {
      assertNoParams(req.body, req.query)
      if (deps.createShortcut) return deps.createShortcut()
      try {
        const raw = await powershell('create-desktop-shortcut.ps1', {}, ['-Json'])
        const parsed = JSON.parse(raw) as { shortcutPath?: unknown; created?: unknown }
        if (typeof parsed.shortcutPath !== 'string' || !parsed.shortcutPath) {
          throw new Error('Invalid shortcut output')
        }
        return { shortcutPath: parsed.shortcutPath, created: parsed.created !== false }
      } catch {
        throw new ApiError(500, 'shortcut_failed')
      }
    })
    api.get('/desktop/autostart', local, async req => {
      assertNoParams(req.body, req.query)
      try {
        const result = JSON.parse(await powershell('setup-autostart.ps1', {}, ['-Status', '-Json'],
          undefined, AbortSignal.timeout(4000)))
        if (result.ok === true && typeof result.installed === 'boolean') {
          return { installed: result.installed, state: result.state, runLevel: result.runLevel }
        }
      } catch { /* Unavailable Task Scheduler is reflected as an unavailable status. */ }
      throw new ApiError(502, 'autostart_status_unavailable')
    })

    api.get('/doctor', shared, async () => {
      await startup
      return doctor.report()
    })
    api.post('/doctor/refresh', local, async () => {
      await startup
      return doctor.report(true)
    })
    api.post<{ Params: { actionId: string } }>('/doctor/fix/:actionId', local, async req =>
      doctor.fix(req.params.actionId))

    api.get('/games', shared, async () => games.list().sort((a, b) => (b.lastPlayedAt ?? 0) - (a.lastPlayedAt ?? 0)).map(game => ({
      adaptGameConfig: true, ...game, configAdapter: adapters.detectForGame(game), iconUrl: game.iconPath ? '/api/v1/games/' + game.id + '/icon' : null,
    })))
    api.post('/games/import', local, async req => {
      if (!isImport(req.body)) throw new ApiError(400, 'invalid_import')
      return games.import(req.body.path)
    })
    api.get('/games/discover', local, async req => {
      assertNoParams(req.body, req.query)
      return discover(true)
    })
    api.post('/games/import-batch', local, async req => {
      assertNoParams(undefined, req.query)
      if (!isBatch(req.body)) throw new ApiError(400, 'invalid_batch_import')
      const { paths, syncApollo } = req.body
      const candidates = new Map((await discover()).map(game => [game.path.toLowerCase(), game]))
      const imported: GameEntry[] = []
      const failures: Array<{ path: string; error: string }> = []
      for (const input of paths) {
        const candidate = candidates.get(input.toLowerCase())
        if (!candidate) { failures.push({ path: input, error: 'unknown_candidate' }); continue }
        try { imported.push(await games.import(candidate.path, candidate)) }
        catch (error) {
          failures.push({ path: input, error: error instanceof ApiError ? error.message : 'import_failed' })
        }
      }
      if (!syncApollo || !imported.length) return { imported, failures }
      try {
        const result = games.sync()
        const reloaded = result.changed && canReload() && await supervisor.restart().catch(() => false)
        return { imported, failures, sync: { ...result, reloaded } }
      } catch {
        return { imported, failures, syncError: 'apollo_sync_failed' }
      }
    })
    api.patch<GameRequest>('/games/:gameId', { ...perGame, ...local }, async req => {
      if (!isEdit(req.body)) throw new ApiError(400, 'invalid_patch')
      if (adapters.pending(req.params.gameId) && (req.body.args !== undefined || req.body.workingDir !== undefined)) {
        const old = games.list().find(g => g.id === req.params.gameId)
        if ((req.body.args ?? old?.args) !== old?.args || (req.body.workingDir ?? old?.workingDir) !== old?.workingDir)
          throw new ApiError(409, 'restore_config_first')
      }
      const game = games.edit(req.params.gameId, req.body)
      return { ...game, configAdapter: adapters.detectForGame(game) }
    })
    api.delete<GameRequest & { Querystring: { syncApollo?: string } }>('/games/:gameId', {
      ...local, schema: { params: gameParams, querystring: object({ syncApollo: { enum: ['true','false'] } }, []) },
    }, async (req, reply) => {
      if (adapters.pending(req.params.gameId)) throw new ApiError(409, 'restore_config_first')
      const synced = games.remove(req.params.gameId, req.query.syncApollo === 'true')
      if (synced?.changed && canReload()) {
        await supervisor.restart().catch(() => false)
      }
      return reply.code(204).send()
    })
    api.post('/games/sync-apollo', local, async () => {
      const syncResult = games.sync()
      let reloaded = false
      if (syncResult.changed && canReload()) {
        reloaded = await supervisor.restart().catch(() => false)
      }
      return { ...syncResult, reloaded }
    })
    api.get<GameRequest>('/games/:gameId/status', perGame, async req => {
      const game = games.list().find(entry => entry.id === req.params.gameId)
      if (!game) throw new ApiError(404, 'unknown_game')
      const query = req.query as { launching?: string; focus?: string }
      const [status, topology] = await Promise.all([
        statusChecker(game, { focus: query.launching === '1' || query.focus === '1' }),
        display.read(),
      ])
      // The launch overlay probes before Apollo has even spawned the game.
      if (!status.running && !status.probeFailed && query.launching !== '1') {
        await display.gameExited(game.id)
      }
      if (status.running && (!active || active.id === game.id || active.expires < now())) {
        if (active?.id !== game.id) telemetry.invalidate()
        active = { id: game.id, expires: now() + 60_000 }
      }
      if (topology.topology === 'unknown') return status
      const { virtualDisplayWidth, virtualDisplayHeight, virtualDisplayHz } = topology
      return { ...status, displayTopology: topology.topology, virtualDisplayWidth, virtualDisplayHeight, virtualDisplayHz,
        gameOnVirtualDisplay: status.running && topology.virtualActive && !topology.clonedWithPhysical &&
          status.gameOnVirtualDisplay === true }
    })
    api.post<GameRequest>('/games/:gameId/focus', perGame, async req => {
      assertNoParams(req.body, req.query)
      const game = games.list().find(entry => entry.id === req.params.gameId)
      if (!game) throw new ApiError(404, 'unknown_game')
      return focusGame(game)
    })
    api.post<GameRequest>('/games/:gameId/launch-test', { ...perGame, ...local }, async req => {
      if (req.body !== undefined || Object.keys(req.query as object).length) throw new ApiError(400, 'unexpected_parameters')
      const game = games.list().find(entry => entry.id === req.params.gameId)
      if (!game) throw new ApiError(404, 'unknown_game')
      await (deps.launch ?? launchGame)(game)
      return { launched: true }
    })
    api.get<GameRequest>('/games/:gameId/icon', perGame, async (req, reply) =>
      reply.type('image/png').send(games.getIcon(req.params.gameId)))

    api.get('/presets/devices', shared, async () => devicePresets)
    api.get('/layouts', shared, async () => layouts.list())
    api.get<GameRequest>('/layouts/:gameId', perGame, async req => layouts.get(req.params.gameId))
    api.put<GameRequest>('/layouts/:gameId', perGame, async req => layouts.put(req.params.gameId, req.body))
    api.delete<GameRequest & { Querystring: { updatedAt?: string } }>('/layouts/:gameId', {
      ...shared, schema: { params: gameParams, querystring: object({ updatedAt: { type: 'string', pattern: '^\\d+$' } }, []) },
    }, async (req, reply) => {
      const expected = req.query.updatedAt
      layouts.remove(req.params.gameId, expected === undefined ? undefined : Number(expected))
      return reply.code(204).send()
    })
  }, { prefix: '/api/v1' })
  return Object.assign(app, { listenTls })
}
