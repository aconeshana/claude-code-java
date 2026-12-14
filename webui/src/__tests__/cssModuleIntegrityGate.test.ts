import { describe, expect, it } from 'vitest'

const ALL_CODE = import.meta.glob(
  [
    '/src/**/*.{ts,tsx}',
    '/vendor/**/*.{ts,tsx}',
    '!/src/**/*.test.{ts,tsx}',
    '!/vendor/**/*.test.{ts,tsx}',
    '!/src/__tests__/**',
  ],
  { query: '?raw', import: 'default', eager: true },
) as Record<string, string>

const ALL_CSS_MODULES = import.meta.glob(
  ['/src/**/*.module.css', '/vendor/**/*.module.css'],
  { query: '?raw', import: 'default', eager: true },
) as Record<string, string>

function extractCssClasses(source: string): Set<string> {
  const s = source
    .replace(/\/\*[\s\S]*?\*\//g, ' ')
    .replace(/url\([^)]*\)/g, 'url()')
    .replace(/"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'/g, '""')
  const selectors: string[] = []
  const walk = (start: number, end: number): void => {
    let i = start
    let segStart = start
    while (i < end) {
      const ch = s[i]
      if (ch === ';') {
        segStart = i + 1
        i += 1
      } else if (ch === '{') {
        const prelude = s.slice(segStart, i).trim()
        let depth = 1
        let j = i + 1
        let hasNested = false
        while (j < end && depth > 0) {
          if (s[j] === '{') {
            depth += 1
            hasNested = true
          } else if (s[j] === '}') {
            depth -= 1
          }
          j += 1
        }
        const bodyStart = i + 1
        const bodyEnd = j - 1
        const lower = prelude.toLowerCase()
        if (lower.startsWith('@keyframes') || lower.startsWith('@-webkit-keyframes')
          || lower.startsWith('@property') || lower.startsWith('@font-face')) {
          // Skip non-selector blocks
        } else if (lower.startsWith('@')) {
          walk(bodyStart, bodyEnd)
        } else {
          selectors.push(prelude)
          if (hasNested) walk(bodyStart, bodyEnd)
        }
        i = j
        segStart = j
      } else {
        i += 1
      }
    }
  }
  walk(0, s.length)
  const classes = new Set<string>()
  const re = /(?<![0-9])\.([a-zA-Z_][a-zA-Z0-9_-]*)/g
  for (const sel of selectors) {
    // Strip :global(...) arguments because CSS Modules does not export global class names.
    const localSel = sel.replace(/:global\([^)]*\)/g, ' ')
    re.lastIndex = 0
    let m: RegExpExecArray | null
    while ((m = re.exec(localSel)) !== null) {
      if (m[1]) classes.add(m[1])
    }
  }
  return classes
}

function resolveImport(fromFile: string, specifier: string): string | null {
  if (specifier.startsWith('@chat-styles/')) {
    return `/vendor/chat-styles/${specifier.slice('@chat-styles/'.length)}`
  }
  if (specifier.startsWith('@dsh-context/')) {
    return `/vendor/dsh-context/${specifier.slice('@dsh-context/'.length)}`
  }
  if (specifier.startsWith('@vendor/')) {
    return `/vendor/${specifier.slice('@vendor/'.length)}`
  }
  if (!specifier.startsWith('.')) return null
  const baseParts = fromFile.split('/').slice(0, -1)
  for (const part of specifier.split('/')) {
    if (part === '' || part === '.') continue
    if (part === '..') baseParts.pop()
    else baseParts.push(part)
  }
  return baseParts.join('/')
}

describe('CSS Module integrity gate', () => {
  it('Gate A: forbids shallow object spread merging of CSS modules (use mergeCssModules instead)', () => {
    const violations: string[] = []
    const spreadRe = /\{\s*\.\.\.\s*(?:vendorCss|localCss)\s*,\s*\.\.\.\s*(?:vendorCss|localCss)\s*\}/
    for (const [file, source] of Object.entries(ALL_CODE)) {
      const stripped = source.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/[^\n]*/g, '')
      if (spreadRe.test(stripped)) {
        violations.push(file)
      }
    }
    expect(
      violations,
      'Shallow `{ ...vendorCss, ...localCss }` overwrites colliding class names; use mergeCssModules(vendorCss, localCss)',
    ).toEqual([])
  })

  it('Gate B: every referenced css.<className> exists in its imported *.module.css file(s)', () => {
    const classCache = new Map<string, Set<string>>()
    for (const [cssPath, cssSource] of Object.entries(ALL_CSS_MODULES)) {
      classCache.set(cssPath, extractCssClasses(cssSource))
    }

    const violations: string[] = []
    const importRe = /import\s+([a-zA-Z_$][a-zA-Z0-9_$]*)\s+from\s+['"]([^'"]+\.module\.css)['"]/g

    for (const [file, source] of Object.entries(ALL_CODE)) {
      const varToClasses = new Map<string, Set<string>>()
      let m: RegExpExecArray | null
      importRe.lastIndex = 0
      while ((m = importRe.exec(source)) !== null) {
        const ident = m[1]!
        const resolved = resolveImport(file, m[2]!)
        if (resolved && classCache.has(resolved)) {
          varToClasses.set(ident, classCache.get(resolved)!)
        }
      }
      if (varToClasses.size === 0) continue

      // Also track merged variables: `const css = mergeCssModules(a, b)` or `const css = { ...a, ...b }`
      const mergeRe = /const\s+([a-zA-Z_$][a-zA-Z0-9_$]*)\s*=\s*(?:mergeCssModules\(([^)]+)\)|\{([^}]+)\})/g
      let mm: RegExpExecArray | null
      while ((mm = mergeRe.exec(source)) !== null) {
        const target = mm[1]!
        const body = mm[2] ?? mm[3] ?? ''
        const combined = new Set<string>()
        let matchedAny = false
        for (const [ident, set] of varToClasses.entries()) {
          if (new RegExp(`\\b${ident}\\b`).test(body)) {
            matchedAny = true
            for (const c of set) combined.add(c)
          }
        }
        if (matchedAny) varToClasses.set(target, combined)
      }

      const strippedCode = source
        .replace(/\/\*[\s\S]*?\*\//g, '')
        .replace(/\/\/[^\n]*/g, '')
      for (const [ident, definedClasses] of varToClasses.entries()) {
        const refRe = new RegExp(`\\b${ident}\\.([a-zA-Z_][a-zA-Z0-9_-]*)\\b`, 'g')
        let rm: RegExpExecArray | null
        while ((rm = refRe.exec(strippedCode)) !== null) {
          const prop = rm[1]!
          if (!definedClasses.has(prop)) {
            violations.push(`${file}: ${ident}.${prop} is not defined in imported CSS module(s)`)
          }
        }
      }
    }

    // Pre-existing undefined CSS class references outside ShellCatalogMenu/SubagentCatalogMenu.
    // Ratchet: ZERO new undefined references may be added anywhere; remove entries as cleaned up.
    const KNOWN_LEGACY_UNDEFINED = new Set([
      '/src/views/ModelsSection.tsx: localCss.input is not defined in imported CSS module(s)',
      '/src/views/ModelsSection.tsx: cardCss.formCard is not defined in imported CSS module(s)',
      '/src/views/ModelsSection.tsx: cardCss.formTitle is not defined in imported CSS module(s)',
      '/src/views/ModelsSection.tsx: cardCss.headerEditor is not defined in imported CSS module(s)',
      '/src/views/ModelsSection.tsx: cardCss.headerPair is not defined in imported CSS module(s)',
      '/src/views/ModelsSection.tsx: cardCss.headerKey is not defined in imported CSS module(s)',
      '/src/views/ModelsSection.tsx: cardCss.headerVal is not defined in imported CSS module(s)',
      '/vendor/ui-primitives/JsonTree.tsx: css.expandIcon is not defined in imported CSS module(s)',
    ])

    const unexpected = violations.filter((v) => !KNOWN_LEGACY_UNDEFINED.has(v))
    const staleLegacy = Array.from(KNOWN_LEGACY_UNDEFINED).filter((v) => !violations.includes(v))
    expect(
      unexpected,
      'Undefined CSS module class references silently evaluate to undefined at runtime',
    ).toEqual([])
    expect(
      staleLegacy,
      'Remove resolved entries from KNOWN_LEGACY_UNDEFINED so the ratchet stays tight',
    ).toEqual([])
  })
})
