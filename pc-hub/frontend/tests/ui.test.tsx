import { expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { ControllerPreview } from '../src/Layouts'
import { hasLongshot, longshot, secondsLeft, templateKey, type Game, type Layout } from '../src/api'

it('bounds the QR timer on both sides of the two-minute interval', () => {
  expect([0,1000,1001,120999,121000,125000].map(t => secondsLeft(121000, t))).toEqual([120,120,120,1,0,0])
})

it('does not rediscover a renamed Longshot entry with a matching source or target', () => {
  expect(hasLongshot([])).toBe(false)
  expect(hasLongshot([{ sourcePath: longshot.toUpperCase() + '\\Longshot.lnk' } as Game])).toBe(true)
  expect(hasLongshot([{ sourcePath: 'x', executable: longshot + '\\LongshotLauncher.exe' } as Game])).toBe(true)
})

it('renders scaled sticks, DPAD, macros, touch area and buttons and separates custom identities', () => {
  const layout: Layout = {
    layoutId: 'preset_action_standard', name: 'test', gameId: 'g', updatedAt: 0, settings: {}, version: 1,
    controls: [
      { id: '1', type: 'BUTTON', label: 'A', x: .5, y: .5, radius: .1 },
      { id: '2', type: 'JOYSTICK', binding: 'LEFT_STICK', x: .1, y: .6 },
      { id: '3', type: 'TOUCH_LOOK_PAD', x: .5, y: .1, width: .4, height: .7 },
      { id: '4', type: 'MACRO_BUTTON', bindings: ['LB','RB'], x: .8, y: .8 },
      { id: '5', type: 'DPAD', x: .35, y: .65 },
    ],
  }
  const svg = renderToStaticMarkup(<ControllerPreview layout={layout}/>)
  for (const text of ['0 0 1568 720','translate(784 360)','触控视角','LB+RB','>L<','>A<','M-1 -3']) {
    expect(svg).toContain(text)
  }
  expect(templateKey(layout)).toBe('preset_action_standard')
  expect(templateKey({ ...layout, updatedAt: 1 })).toBe('game:g')
})
