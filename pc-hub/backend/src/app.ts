import { ExtendedDisplayGuard } from './display/topology.js'
import Fastify from 'fastify'
import { existsSync, readFileSync } from 'node:fs'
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
import { config, type Config } from './config/index.js'
import { ajv, ApiError, powershell } from './core.js'
import { installUI } from './ui.js'
import { launchGame } from './games/launch.js'
import { createGameStatusChecker, type GameFocusResult, type GameStatus } from './games/status.js'
import { discovery, lanIPs } from './discovery/index.js'
import { Doctor } from './doctor/index.js'
import { GameConfigAdapterRegistry, type StreamRenderTarget } from './games/adapters/index.js'
import { Games, type Edit, type GameEntry } from './games/index.js'
import { devicePresets, Layouts } from './layouts/index.js'
import { installAuth } from './middleware/auth.js'
import { Pairing, type Claim } from './pairing/index.js'

interface Dependencies {
  displayRunner?: typeof powershell
  cfg?: Config
  now?: () => number
  ips?: () => string[]
  supervisor?: ManagedEngineSupervisor
  apollo?: ApolloClient
  apolloRoots?: string[]
  bootstrapExec?: BootstrapExec
  closeGame?: (game: GameEntry) => Promise<boolean>
  focusGame?: (game: GameEntry) => Promise<GameFocusResult>
  gameStatus?: (game: GameEntry, opts?: { focus?: boolean }) => Promise<GameStatus>
  isElevated?: () => boolean | Promise<boolean>
  createShortcut?: () => Promise<{ shortcutPath: string; created: boolean }>
  doctor?: Pick<Doctor, 'report' | 'fix'>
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
  const pairing = new Pairing(cfg, now, ips)
  const apollo = deps.apollo ?? apolloClient(cfg.dataDir)
  const games = deps.games ?? new Games(cfg.dataDir, cfg.apolloDir)
  const probe = createGameStatusChecker(now)
  const statusChecker = deps.gameStatus ?? probe
  const adapters = new GameConfigAdapterRegistry(cfg.dataDir, () => games.list(), statusChecker)
  const display = new ExtendedDisplayGuard(deps.displayRunner, statusChecker, id => adapters.restoreForGame(id))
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
  installAuth(app, pairing)
  installUI(app, deps.frontend)
  const credentialFile = join(cfg.dataDir, 'apollo.dpapi')
  let saving = false
  const initialize = () => bootstrapCore({
    apollo, apolloDir: cfg.apolloDir, credentialFile, apolloRoots: deps.apolloRoots, exec: deps.bootstrapExec,
  })
  const supervisor = deps.supervisor ?? new ManagedEngineSupervisor({
    managedEngine: cfg.managedEngine,
    binaryPath: () => findApolloBinary(cfg.apolloDir, deps.apolloRoots),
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
    publish()
    recovery = adapters.restoreAllPending().catch(() => undefined)
    startup = supervisor.start().catch(() => false)
    await startup
    void doctor.report().catch(() => undefined)
  })
  app.addHook('preClose', async () => {
    if (doctor instanceof Doctor) doctor.stop()
    await display.close()
    await supervisor.close()
  })
  app.addHook('onClose', async () => mdns.close())

  app.register(async api => {
    api.get('/health', open, async () => ({
      status: 'ok', hostId: pairing.hostId, hostName: cfg.hostName, version: '0.1.0',
    }))
    api.post('/pair/session', local, async () => pairing.create())
    api.post('/pair/claim', open, async req => {
      if (!isClaim(req.body)) throw new ApiError(400, 'invalid_claim')
      const result = pairing.claim(req.body)
      publish()
      return result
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
      const binaryPath = findApolloBinary(cfg.apolloDir, deps.apolloRoots)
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
          if (!ready) return { ...result, ready: false, reason: 'apollo_unreachable' }
        }
        if (verified !== undefined) verifiedState = verified
        return result
      } finally { saving = false }
    })
    api.post('/apollo/restart', local, async req => {
      assertNoParams(req.body, req.query)
      try {
        return { restarted: await supervisor.restart() }
      } catch {
        throw new ApiError(502, 'apollo_unreachable')
      }
    })
    api.get('/apollo/display-mode', local, async () => displayMode())
    api.get('/display/topology', shared, async () => display.read())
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
      return { ok: true, ...await adapters.prepareForStream(game, target) }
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

    api.get('/doctor', shared, async () => doctor.report())
    api.post('/doctor/refresh', local, async () => doctor.report(true))
    api.post<{ Params: { actionId: string } }>('/doctor/fix/:actionId', local, async req =>
      doctor.fix(req.params.actionId))

    api.get('/games', shared, async () => games.list().map(game => ({
      adaptGameConfig: true, ...game, configAdapter: adapters.detectForGame(game), iconUrl: game.iconPath ? '/api/v1/games/' + game.id + '/icon' : null,
    })))
    api.post('/games/import', local, async req => {
      if (!isImport(req.body)) throw new ApiError(400, 'invalid_import')
      return games.import(req.body.path)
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
        await display.stop(game.id)
        await adapters.restoreForGame(game.id).catch(() => undefined)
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
  return app
}
