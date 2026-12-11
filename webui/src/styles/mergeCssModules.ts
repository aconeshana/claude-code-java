/**
 * Combines two CSS Modules without dropping colliding class names.
 *
 * Shallow object spread (`{ ...vendorCss, ...localCss }`) silently overwrites
 * `vendorCss[key]` whenever `localCss` defines an override or responsive rule
 * for the same class name. This helper concatenates both scoped class names so
 * the base vendor styles always remain active alongside local overrides.
 */
export function mergeCssModules(
  base: Readonly<Record<string, string>>,
  overrides: Readonly<Record<string, string>>,
): Readonly<Record<string, string>> {
  const baseKeys = Object.keys(base)
  const overrideKeys = Object.keys(overrides)
  // Under Vitest's CSS-module stub, imported CSS modules are empty-key Proxies
  // that return the property name on access. Spreading them yields `{}` and
  // drops every class name to `undefined`, so preserve dynamic lookup via Proxy
  // whenever either side has no enumerable own keys.
  if (baseKeys.length === 0 || overrideKeys.length === 0) {
    return new Proxy({} as Record<string, string>, {
      get(_target, prop) {
        if (typeof prop !== 'string') return undefined
        const b = base[prop]
        const o = overrides[prop]
        if (b && o) return b === o ? b : `${b} ${o}`
        return b || o
      },
    })
  }
  const merged: Record<string, string> = { ...base }
  for (const [key, localClass] of Object.entries(overrides)) {
    if (!localClass) continue
    const baseClass = merged[key]
    merged[key] = baseClass ? `${baseClass} ${localClass}` : localClass
  }
  return merged
}
