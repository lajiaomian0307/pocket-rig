import { describe, expect, it } from 'vitest'
import { ajv, schema } from '../src/core.js'
import { base, fixture, pair, remoteAddress } from './fixture.js'

describe('Layout contract and optimistic writes', () => {
  it('exports four valid built-ins and three GT8 Pro HEVC presets', async () => {
    const { app } = fixture()
    const presets = (await app.inject(base + '/presets/devices')).json()
    const contract = schema('device-preset')
    expect(presets).toEqual(contract.examples)
    for (const p of presets) expect(ajv.validate(contract, p)).toBe(true)
    expect(presets.map((p: Record<string, unknown>) => [p.width,p.height,p.fps,p.bitrateMbps,p.codec,p.bitDepth,p.hdr])).toEqual([
      [2352,1080,144,55,'HEVC',10,false], [3136,1440,120,80,'HEVC',10,true], [1960,900,60,25,'HEVC',10,false],
    ])
    expect(presets[0].recommended).toBe(true)
    const layouts = (await app.inject(base + '/layouts')).json()
    expect(layouts.map((p: { layoutId: string }) => p.layoutId)).toEqual([
      'preset_action_standard','preset_fps_touch_look','preset_indie_minimal','preset_longshot_default',
    ])
    const validate = ajv.compile(schema('controller-layout'))
    for (const template of layouts) expect(validate(template)).toBe(true)
  })

  it('round-trips JSON, resolves concurrent edits, reads persisted profile and resets to default', async () => {
    const { app, cfg } = fixture()
    const url = base + '/layouts/game_test'
    const headers = await pair(app)
    const read = async () => (await app.inject({ url, headers, remoteAddress })).json()
    const original = await read()
    expect(original).toMatchObject({ updatedAt: 0, layoutId: 'preset_action_standard', gameId: 'game_test' })
    const put = (payload: object) => app.inject({ method: 'PUT', url, payload, headers, remoteAddress })
    const edited = { ...original, name: '自定义', layoutId: 'custom' }
    const first = (await put(edited)).json()
    expect(first.updatedAt).toBeGreaterThan(0)
    expect(await read()).toEqual(first)
    expect((await app.inject(base + '/layouts')).json()).toHaveLength(5)
    const results = await Promise.all([put({ ...first, name: '手机' }), put({ ...first, name: '电脑' })])
    expect(results.map(r => r.statusCode).sort()).toEqual([200,409])
    const saved = results.find(r => r.statusCode === 200)!.json()
    expect(saved.updatedAt).toBeGreaterThan(first.updatedAt)
    expect((await fixture({ cfg }).app.inject(url)).json()).toEqual(saved)
    const del = (time: number) => app.inject({ method: 'DELETE', url: url + '?updatedAt=' + time, headers, remoteAddress })
    expect((await del(first.updatedAt)).statusCode).toBe(409)
    expect((await del(saved.updatedAt)).statusCode).toBe(204)
    expect(await read()).toEqual(original)
    expect((await put(saved)).statusCode).toBe(409)
    expect((await del(saved.updatedAt)).statusCode).toBe(404)
  })

  it('rejects cross-game writes, duplicates, invalid dimensions and unrecognized control types', async () => {
    const { app } = fixture()
    const url = base + '/layouts/example'
    const layout = (await app.inject(url)).json()
    const first = layout.controls[0]
    for (const bad of [
      { gameId: 'different' }, { controls: [first, first] }, { controls: [] },
      { settings: { ...layout.settings, globalOpacity: -1 } },
      ...[{ type: 'NOPE' }, { x: 1.01 }, { radius: 0 }, { type: 'TOUCH_LOOK_PAD' }, { type: 'MACRO_BUTTON' }]
        .map(patch => ({ controls: [{ ...first, ...patch }] })),
    ]) {
      const res = await app.inject({ method: 'PUT', url, payload: { ...layout, ...bad } })
      expect(res.statusCode).toBe(400)
    }
    expect((await app.inject(url)).json()).toEqual(layout)
  })
})
