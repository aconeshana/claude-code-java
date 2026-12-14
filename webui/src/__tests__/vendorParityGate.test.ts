import { describe, expect, it } from 'vitest'

interface VendorLockEntry {
  upstreamRepo: string
  commit: string
  upstreamPaths: string[]
  kind: 'css' | 'code'
  upstreamClasses?: string[]
}

interface VendorLock {
  schemaVersion: number
  thresholds: {
    cssMinContainment: number
    codeMinContainment: number
  }
  excludedVendorDirs: string[]
  files: Record<string, VendorLockEntry>
}

const LOCK_RAW = import.meta.glob('/vendor-lock.json', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>

const FINGERPRINTS_RAW = import.meta.glob('/vendor-fingerprints.json', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>

const VENDOR_FILES = import.meta.glob(
  ['/vendor/**/*.{ts,tsx,css}', '!/vendor/**/*.test.ts', '!/vendor/**/*.test.tsx'],
  { query: '?raw', import: 'default', eager: true },
) as Record<string, string>

const LOCK: VendorLock = JSON.parse(LOCK_RAW['/vendor-lock.json'] ?? '{}')
const FINGERPRINTS: Record<string, string[]> = JSON.parse(
  FINGERPRINTS_RAW['/vendor-fingerprints.json'] ?? '{}',
)

/**
 * Zero-debt, zero-loophole upstream parity gate.
 * Every file under webui/vendor/ MUST strictly satisfy:
 *   - L1: mapped to pinned upstream source(s) (0 exceptions allowed)
 *   - L2: 0 CSS classes outside upstreamClasses
 *   - L3: >= 80% line containment for CSS, >= 50% for TS/TSX
 */
const LEGACY_L2_CSS_EXTRA_CLASSES: Readonly<Record<string, readonly string[]>> = {}

const LEGACY_L3_CSS_FLOORS: Readonly<Record<string, number>> = {}

const LEGACY_L3_CODE_FLOORS: Readonly<Record<string, number>> = {}

const UTF8 = new TextEncoder()

function fnv1a32(line: string): string {
  let hash = 0x811c9dc5
  const bytes = UTF8.encode(line)
  for (let i = 0; i < bytes.length; i += 1) {
    hash ^= bytes[i] ?? 0
    hash = Math.imul(hash, 0x01000193) >>> 0
  }
  return hash.toString(16).padStart(8, '0')
}

function normalizeLines(source: string): string[] {
  const out: string[] = []
  for (const raw of source.split(/\r?\n/)) {
    const line = raw.trim()
    if (!line || line.startsWith('//') || line.startsWith('*') || line.startsWith('/*')) continue
    out.push(line)
  }
  return out
}

function extractCssClasses(source: string): string[] {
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
    re.lastIndex = 0
    let m: RegExpExecArray | null
    while ((m = re.exec(sel)) !== null) {
      if (m[1]) classes.add(m[1])
    }
  }
  return Array.from(classes).sort()
}

function resolveVendorCssImport(fromRel: string, specifier: string): string | null {
  if (specifier.startsWith('@chat-styles/')) {
    return `chat-styles/${specifier.slice('@chat-styles/'.length)}`
  }
  if (specifier.startsWith('@vendor/')) {
    return specifier.slice('@vendor/'.length)
  }
  if (!specifier.startsWith('.')) return null
  const parts = fromRel.split('/').slice(0, -1)
  for (const part of specifier.split('/')) {
    if (part === '' || part === '.') continue
    if (part === '..') parts.pop()
    else parts.push(part)
  }
  return parts.join('/')
}

function collectVendorSources(): Map<string, string> {
  const map = new Map<string, string>()
  for (const [globKey, content] of Object.entries(VENDOR_FILES)) {
    const rel = globKey.replace(/^\/vendor\//, '')
    const top = rel.split('/')[0] ?? ''
    if (LOCK.excludedVendorDirs.includes(top)) continue
    map.set(rel, content)
  }
  return map
}

function computeContainment(rel: string, content: string): { containment: number; lineCount: number } {
  const upstreamSet = new Set(FINGERPRINTS[rel] ?? [])
  const lines = normalizeLines(content)
  if (lines.length === 0) return { containment: 1, lineCount: 0 }
  let hits = 0
  for (const line of lines) {
    if (upstreamSet.has(fnv1a32(line))) hits += 1
  }
  return { containment: hits / lines.length, lineCount: lines.length }
}

describe('WebUI upstream vendor parity gate (zero-loophole L1 + L2 + L3 ratchet)', () => {
  const sources = collectVendorSources()
  const diskFiles = Array.from(sources.keys()).sort()

  it('L1: 100% of webui/vendor/ files map to pinned upstream sources (zero local-only files)', () => {
    const unregistered = diskFiles.filter((f) => !(f in LOCK.files))
    const stale = Object.keys(LOCK.files).filter((f) => !sources.has(f))
    const missingUpstream = diskFiles.filter((f) => {
      const entry = LOCK.files[f]
      return !entry || !entry.commit || !entry.upstreamPaths || entry.upstreamPaths.length === 0
    })

    const violations = [
      ...unregistered.map((f) => `[UNREGISTERED] vendor/${f}`),
      ...stale.map((f) => `[STALE-LOCK] vendor/${f}`),
      ...missingUpstream.map((f) => `[NO-UPSTREAM] vendor/${f}`),
    ]
    expect(violations).toEqual([])
  })

  it('L2: vendored CSS introduces zero new non-upstream classes (monotonic legacy ratchet)', () => {
    const violations: string[] = []
    for (const rel of diskFiles) {
      const entry = LOCK.files[rel]
      if (!entry || entry.kind !== 'css' || !entry.upstreamClasses) continue
      const upstreamSet = new Set(entry.upstreamClasses)
      const localClasses = extractCssClasses(sources.get(rel) ?? '')
      const extra = localClasses.filter((c) => !upstreamSet.has(c))
      const legacy = LEGACY_L2_CSS_EXTRA_CLASSES[rel]

      if (!legacy) {
        if (extra.length > 0) {
          violations.push(
            `[NEW-EXTRA-CSS] vendor/${rel}: +${extra.length} [${extra.join(', ')}]`,
          )
        }
      } else {
        const legacySet = new Set(legacy)
        const added = extra.filter((c) => !legacySet.has(c))
        const removed = legacy.filter((c) => !extra.includes(c))
        if (added.length > 0) {
          violations.push(
            `[RATCHET-REGRESSION] vendor/${rel}: added non-upstream classes [${added.join(', ')}]`,
          )
        }
        if (removed.length > 0) {
          violations.push(
            `[TIGHTEN-RATCHET] vendor/${rel}: remove cleaned-up classes [${removed.join(', ')}] from LEGACY_L2_CSS_EXTRA_CLASSES`,
          )
        }
      }
    }
    for (const rel of Object.keys(LEGACY_L2_CSS_EXTRA_CLASSES)) {
      if (!sources.has(rel)) {
        violations.push(`[TIGHTEN-RATCHET] remove deleted/moved file vendor/${rel} from LEGACY_L2_CSS_EXTRA_CLASSES`)
      }
    }
    expect(violations).toEqual([])
  })

  it('L3: vendored CSS stays >= 80% line containment (monotonic legacy ratchet)', () => {
    const violations: string[] = []
    const threshold = LOCK.thresholds.cssMinContainment
    for (const rel of diskFiles) {
      const entry = LOCK.files[rel]
      if (!entry || entry.kind !== 'css') continue
      const { containment, lineCount } = computeContainment(rel, sources.get(rel) ?? '')
      const floor = LEGACY_L3_CSS_FLOORS[rel]
      if (floor === undefined) {
        if (containment < threshold) {
          violations.push(
            `[BELOW-80%] vendor/${rel}: ${(containment * 100).toFixed(1)}% (${lineCount} lines)`,
          )
        }
      } else {
        if (containment < floor) {
          violations.push(
            `[RATCHET-REGRESSION] vendor/${rel}: ${(containment * 100).toFixed(1)}% < legacy floor ${(floor * 100).toFixed(0)}%`,
          )
        } else if (containment >= threshold) {
          violations.push(
            `[TIGHTEN-RATCHET] vendor/${rel}: now ${(containment * 100).toFixed(1)}% >= 80%; remove from LEGACY_L3_CSS_FLOORS`,
          )
        }
      }
    }
    for (const rel of Object.keys(LEGACY_L3_CSS_FLOORS)) {
      if (!sources.has(rel)) {
        violations.push(`[TIGHTEN-RATCHET] remove deleted/moved file vendor/${rel} from LEGACY_L3_CSS_FLOORS`)
      }
    }
    expect(violations).toEqual([])
  })

  it('L3: vendored TS/TSX stays >= 50% line containment (monotonic legacy ratchet)', () => {
    const violations: string[] = []
    const threshold = LOCK.thresholds.codeMinContainment
    for (const rel of diskFiles) {
      const entry = LOCK.files[rel]
      if (!entry || entry.kind !== 'code') continue
      const { containment, lineCount } = computeContainment(rel, sources.get(rel) ?? '')
      const floor = LEGACY_L3_CODE_FLOORS[rel]
      if (floor === undefined) {
        if (containment < threshold) {
          violations.push(
            `[BELOW-50%] vendor/${rel}: ${(containment * 100).toFixed(1)}% (${lineCount} lines)`,
          )
        }
      } else {
        if (containment < floor) {
          violations.push(
            `[RATCHET-REGRESSION] vendor/${rel}: ${(containment * 100).toFixed(1)}% < legacy floor ${(floor * 100).toFixed(0)}%`,
          )
        } else if (containment >= threshold) {
          violations.push(
            `[TIGHTEN-RATCHET] vendor/${rel}: now ${(containment * 100).toFixed(1)}% >= 50%; remove from LEGACY_L3_CODE_FLOORS`,
          )
        }
      }
    }
    for (const rel of Object.keys(LEGACY_L3_CODE_FLOORS)) {
      if (!sources.has(rel)) {
        violations.push(`[TIGHTEN-RATCHET] remove deleted/moved file vendor/${rel} from LEGACY_L3_CODE_FLOORS`)
      }
    }
    expect(violations).toEqual([])
  })

  it('L4: paired and imported vendor TSX/CSS modules pin the same upstream commit (prevents cross-version drift)', () => {
    const violations: string[] = []
    const checked = new Set<string>()
    const checkPair = (tsxRel: string, cssRel: string): void => {
      const pairKey = `${tsxRel}->${cssRel}`
      if (checked.has(pairKey)) return
      checked.add(pairKey)
      const tsxEntry = LOCK.files[tsxRel]
      const cssEntry = LOCK.files[cssRel]
      if (!tsxEntry || !cssEntry) return
      if (cssEntry.commit !== tsxEntry.commit) {
        violations.push(
          `[PAIRED-COMMIT-MISMATCH] vendor/${cssRel} (${cssEntry.commit.slice(0, 12)}) != vendor/${tsxRel} (${tsxEntry.commit.slice(0, 12)})`,
        )
      }
    }

    // 1. Same-basename pairs (`Foo.tsx` <-> `Foo.module.css`)
    for (const rel of Object.keys(LOCK.files)) {
      if (!rel.endsWith('.module.css')) continue
      const tsxRel = `${rel.slice(0, -'.module.css'.length)}.tsx`
      checkPair(tsxRel, rel)
    }

    // 2. All `import ... from '*.module.css'` edges inside vendored TSX files (same-package & @chat-styles/)
    const cssImportRe = /import\s+(?:[a-zA-Z_$][a-zA-Z0-9_$]*\s+from\s+)?['"]([^'"]+\.module\.css)['"]/g
    for (const [rel, source] of sources.entries()) {
      if (!rel.endsWith('.tsx')) continue
      cssImportRe.lastIndex = 0
      let m: RegExpExecArray | null
      while ((m = cssImportRe.exec(source)) !== null) {
        const target = resolveVendorCssImport(rel, m[1]!)
        if (target) {
          checkPair(rel, target)
        }
      }
    }

    expect(violations).toEqual([])
  })
})
