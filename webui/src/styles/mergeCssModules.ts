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
  const merged: Record<string, string> = { ...base }
  for (const [key, localClass] of Object.entries(overrides)) {
    if (!localClass) continue
    const baseClass = merged[key]
    merged[key] = baseClass ? `${baseClass} ${localClass}` : localClass
  }
  return merged
}
