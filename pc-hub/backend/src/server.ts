import { buildApp } from './app.js'
import { config } from './config/index.js'

const cfg = config()
const app = buildApp({ cfg })
try {
  const address = await app.listen({ host: cfg.host, port: cfg.port })
  console.log('Game Connector listening at ' + address)
  process.send?.({ type: 'ready', port: cfg.port })
  const shutdown = async () => {
    await app.close()
    if (process.connected) process.disconnect()
  }
  if (process.send) {
    process.once('message', message => { if (message === 'shutdown') void shutdown() })
    process.once('disconnect', () => { void app.close() })
  }
  process.once('SIGINT', shutdown)
  process.once('SIGTERM', shutdown)
} catch {
  console.error('Failed to start Game Connector. Check GC_HOST, GC_PORT and data directory permissions.')
  await app.close()
  if (process.connected) process.disconnect()
  process.exitCode = 1
}
