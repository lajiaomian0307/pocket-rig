import { join } from 'node:path'
import { ajv, ApiError, schema, Table } from '../core.js'

interface Control {
  id: string
  type: 'JOYSTICK' | 'BUTTON' | 'MACRO_BUTTON' | 'TOUCH_LOOK_PAD' | 'DPAD'
  x: number
  y: number
  [property: string]: unknown
}
export interface Layout {
  layoutId: string
  gameId: string
  name: string
  version: 1
  updatedAt: number
  settings: {
    globalOpacity: number; autoHideOnPhysicalGamepad: boolean; hapticFeedback: boolean
    leftStickDeadzone: number; rightStickDeadzone: number; touchLookSensitivity: number
  }
  controls: Control[]
}

const valid = ajv.compile<Layout>(schema('controller-layout'))
const deviceSchema = schema('device-preset')
const validDevice = ajv.compile(deviceSchema)
const presets = deviceSchema.examples
if (!Array.isArray(presets) || !presets.every(p => validDevice(p))) throw new Error('Invalid device preset')
export const devicePresets: unknown[] = presets

function button(binding: string, x: number, y: number, radius = 0.047): Control {
  return {
    type: 'BUTTON', id: 'btn_' + binding, binding, label: binding,
    x, y, radius, mode: 'MOMENTARY',
  }
}
const left: Control = {
  type: 'JOYSTICK', id: 'left', x: 0.14, y: 0.69, radius: 0.11, binding: 'LEFT_STICK',
  pressBinding: 'L3', floating: true, opacity: 0.7,
}
const right: Control = {
  type: 'JOYSTICK', id: 'right', x: 0.66, y: 0.78, radius: 0.1, binding: 'RIGHT_STICK',
  pressBinding: 'R3', floating: false, opacity: 0.65,
}
const dpad: Control = { type: 'DPAD', binding: 'DPAD', id: 'dpad', x: 0.30, y: 0.79, radius: 0.093 }
const look: Control = {
  type: 'TOUCH_LOOK_PAD', id: 'look', binding: 'RIGHT_STICK',
  x: 0.50, y: 0.14, width: 0.47, height: 0.76, sensitivity: 1.4, opacity: 0.08,
}
const menu = [button('BACK', 0.44, 0.09, 0.032), button('START', 0.56, 0.09, 0.032)]
const face = [button('A', 0.86, 0.8, 0.056), button('B', 0.93, 0.64),
  button('X', 0.79, 0.64), button('Y', 0.86, 0.48)]
const shoulders = [button('LT', 0.09, 0.19), button('LB', 0.2, 0.19),
  button('RB', 0.8, 0.19), button('RT', 0.91, 0.19)]
const macro: Control = {
  type: 'MACRO_BUTTON', id: 'combo', bindings: ['LB', 'RB'], label: 'L+R',
  x: 0.71, y: 0.43, radius: 0.044,
}

function template(layoutId: string, name: string, controls: Control[], sensitivity = 1): Layout {
  return {
    layoutId, name, gameId: 'template', updatedAt: 0, version: 1,
    settings: {
      globalOpacity: 0.65, autoHideOnPhysicalGamepad: true, hapticFeedback: true,
      leftStickDeadzone: 0.12, rightStickDeadzone: 0.10, touchLookSensitivity: sensitivity,
    },
    controls: [...controls, ...menu],
  }
}

export const templates = [
  template('preset_action_standard', '标准动作手柄', [left, right, dpad, ...shoulders, ...face]),
  template('preset_fps_touch_look', '3D 视角触控增强',
    [look, left, dpad, ...shoulders, ...face, button('R3', 0.67, 0.82)], 1.5),
  template('preset_indie_minimal', '极简独立游戏',
    [{ ...dpad, x: 0.15, y: 0.7, radius: 0.13 }, button('A', 0.81, 0.75, 0.063), button('B', 0.91, 0.57, 0.054)]),
  template('preset_longshot_default', 'Longshot 默认布局',
    [look, left, right, dpad, ...shoulders, ...face, macro], 1.35),
]
if (!templates.every(t => valid(t))) throw new Error('Invalid controller templates')

export class Layouts {
  private table: Table<Layout>
  constructor(dir: string, private defaultId: (id: string) => string | undefined) {
    this.table = new Table<Layout>(join(dir, 'layouts.json'), valid)
  }

  list() { return [...templates, ...this.table.read()] }
  get(gameId: string) {
    const custom = this.table.read().find(row => row.gameId === gameId)
    if (custom) return custom
    const id = this.defaultId(gameId)
    const fallback = templates.find(t => t.layoutId === id) ?? templates[0]!
    return { ...fallback, gameId }
  }

  put(gameId: string, input: unknown) {
    if (!valid(input) || input.gameId !== gameId ||
      new Set(input.controls.map(c => c.id)).size !== input.controls.length) {
      throw new ApiError(400, 'invalid_layout')
    }
    const rows = this.table.read()
    const previous = rows.find(row => row.gameId === gameId)
    if ((previous?.updatedAt ?? 0) !== input.updatedAt) throw new ApiError(409, 'layout_conflict')
    const saved = { ...input, updatedAt: Math.max(Date.now(), input.updatedAt + 1) }
    this.table.write([...rows.filter(row => row.gameId !== gameId), saved])
    return saved
  }

  remove(gameId: string, expected?: number) {
    const rows = this.table.read()
    const current = rows.find(row => row.gameId === gameId)
    if (!current) throw new ApiError(404, 'unknown_layout')
    if (expected !== undefined && expected !== current.updatedAt) throw new ApiError(409, 'layout_conflict')
    this.table.write(rows.filter(row => row !== current))
  }
}
