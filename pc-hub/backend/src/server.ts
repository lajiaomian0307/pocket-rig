import { buildApp } from './app.js'
import { config } from './config/index.js'

const cfg = config()
let app: ReturnType<typeof buildApp> | undefined
try {
  const server = app = buildApp({ cfg })
  const address = await server.listen({ host: cfg.host, port: cfg.port })
  await server.listenTls()
  console.log('Game Connector listening at ' + address)
  if (cfg.tlsPort) console.log('Game Connector HTTPS listening on port ' + cfg.tlsPort)
  process.send?.({ type: 'ready', port: cfg.port })
  let closing: Promise<void> | undefined
  const shutdown = () => closing ??= server.close().then(() => {
    if (process.connected) process.disconnect()
  })
  if (process.send) {
    process.once('message', message => { if (message === 'shutdown') void shutdown() })
    process.once('disconnect', () => { void shutdown() })
  }
  process.once('SIGINT', shutdown)
  process.once('SIGTERM', shutdown)
} catch {
  console.error('Failed to start Game Connector. Check GC_HOST, GC_PORT, GC_TLS_PORT and data directory permissions.')
  await app?.close()
  if (process.connected) process.disconnect()
  process.exitCode = 1
}
