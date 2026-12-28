import { createHash, createPrivateKey, generateKeyPairSync, randomBytes, sign, X509Certificate } from 'node:crypto'
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, renameSync, rmSync, writeFileSync } from 'node:fs'
import { join } from 'node:path'

function der(tag: number, ...parts: Buffer[]) {
  const body = Buffer.concat(parts)
  const length = body.length < 128 ? [body.length] : body.length < 256
    ? [0x81, body.length] : [0x82, body.length >> 8, body.length & 0xff]
  return Buffer.concat([Buffer.from([tag, ...length]), body])
}

const sequence = (...parts: Buffer[]) => der(0x30, ...parts)
const oid = (hex: string) => der(0x06, Buffer.from(hex, 'hex'))
const bits = (bytes: Buffer, unused = 0) => der(0x03, Buffer.from([unused]), bytes)
function certificateTime(date: Date) {
  const generalized = date.getUTCFullYear() >= 2050
  return der(generalized ? 0x18 : 0x17,
    Buffer.from(date.toISOString().slice(generalized ? 0 : 2, 19).replace(/[-T:]/g, '') + 'Z'))
}

function generateIdentity() {
  const { publicKey, privateKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' })
  const algorithm = sequence(oid('2a8648ce3d040302')) // ecdsa-with-SHA256
  const name = sequence(der(0x31, sequence(oid('550403'), der(0x0c, Buffer.from('localhost')))))
  const start = new Date(Date.now() - 24 * 60 * 60 * 1000)
  const end = new Date(start)
  end.setUTCFullYear(start.getUTCFullYear() + 10)
  const serial = randomBytes(16)
  serial[0] = (serial[0]! & 0x7f) || 1 // Positive, minimally encoded ASN.1 INTEGER.
  const extension = (id: string, value: Buffer, critical = false) =>
    sequence(oid(id), ...(critical ? [der(0x01, Buffer.from([0xff]))] : []), der(0x04, value))
  const extensions = der(0xa3, sequence(
    extension('551d13', sequence(), true), // basicConstraints, CA defaults to FALSE
    extension('551d0f', bits(Buffer.from([0x80]), 7), true), // digitalSignature
    extension('551d25', sequence(oid('2b06010505070301'))), // serverAuth
    extension('551d11', sequence(der(0x82, Buffer.from('localhost')), der(0x87, Buffer.from([127, 0, 0, 1])))),
  ))
  const tbs = sequence(der(0xa0, der(0x02, Buffer.from([2]))), der(0x02, serial), algorithm, name,
    sequence(certificateTime(start), certificateTime(end)), name, publicKey.export({ type: 'spki', format: 'der' }), extensions)
  const cert = sequence(tbs, algorithm, bits(sign('sha256', tbs, privateKey)))
  const certPem = '-----BEGIN CERTIFICATE-----\n' + cert.toString('base64').match(/.{1,64}/g)!.join('\n') +
    '\n-----END CERTIFICATE-----\n'
  const keyPem = privateKey.export({ type: 'pkcs8', format: 'pem' })
  return { keyPem, certPem }
}

export function loadOrCreateTlsIdentity(dataDir: string) {
  const dir = join(dataDir, 'tls')
  if (!existsSync(dir)) {
    mkdirSync(dataDir, { recursive: true })
    const staging = mkdtempSync(join(dataDir, 'tls-'))
    try {
      const { keyPem, certPem } = generateIdentity()
      writeFileSync(join(staging, 'key.pem'), keyPem, { mode: 0o600, flag: 'wx', flush: true })
      writeFileSync(join(staging, 'cert.pem'), certPem, { mode: 0o600, flag: 'wx', flush: true })
      // Publish the pair together. A concurrent starter can only win with a complete identity.
      try { renameSync(staging, dir) }
      catch (error) { if (!existsSync(dir)) throw error }
    } finally { rmSync(staging, { recursive: true, force: true }) }
  }
  const keyPath = join(dir, 'key.pem')
  const certPath = join(dir, 'cert.pem')
  const keyPem = readFileSync(keyPath, 'utf8')
  const certPem = readFileSync(certPath, 'utf8')
  const cert = new X509Certificate(certPem)
  if (!cert.checkPrivateKey(createPrivateKey(keyPem)) || !cert.verify(cert.publicKey))
    throw new Error('Invalid persisted TLS identity')
  chmodSync(keyPath, 0o600)
  chmodSync(certPath, 0o600)
  return { keyPem, certPem, sha256: createHash('sha256').update(cert.raw).digest('hex') }
}
