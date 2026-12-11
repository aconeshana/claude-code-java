import { describe, expect, it } from 'vitest'
import { mergeCssModules } from './mergeCssModules'

describe('mergeCssModules', () => {
  it('concatenates colliding keys instead of overwriting vendor classes', () => {
    const vendor = { trigger: '_trigger_vendor', menu: '_menu_vendor' }
    const local = { trigger: '_trigger_local', sectionHeader: '_sectionHeader_local' }
    expect(mergeCssModules(vendor, local)).toEqual({
      trigger: '_trigger_vendor _trigger_local',
      menu: '_menu_vendor',
      sectionHeader: '_sectionHeader_local',
    })
  })

  it('preserves dynamic class lookups when both modules are Vitest stub proxies', () => {
    const stub = () => new Proxy({} as Record<string, string>, {
      get(_t, prop) { return typeof prop === 'string' ? prop : undefined },
    })
    const merged = mergeCssModules(stub(), stub())
    expect(merged.headerHidden).toBe('headerHidden')
  })
})
