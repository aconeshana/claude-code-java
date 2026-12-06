import { describe, expect, it } from 'vitest'

const UPSTREAM_MD = import.meta.glob('/UPSTREAM.md', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>

const INDEX_HTML = import.meta.glob('/index.html', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>

const VENDOR_ALL_FILES = import.meta.glob('/vendor/**/*', {
  query: '?raw',
  import: 'default',
})

const SRC_TSX_FILES = import.meta.glob(
  ['/src/**/*.tsx', '!/src/**/*.test.tsx'],
  { query: '?raw', import: 'default', eager: true },
) as Record<string, string>

const SRC_PROD_FILES = import.meta.glob(
  ['/src/**/*.ts', '/src/**/*.tsx', '!/src/**/*.test.ts', '!/src/**/*.test.tsx', '!/src/api/client.ts'],
  { query: '?raw', import: 'default', eager: true },
) as Record<string, string>

const TOKEN_TS = import.meta.glob('/src/api/token.ts', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>

const THEME_TS = import.meta.glob('/src/theme.ts', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>

const BRAND_SVGS = import.meta.glob('/public/*.svg', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>

const THEME_SHEETS = import.meta.glob('/vendor/theme/styles/*.css', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>

const GLOBAL_CSS = import.meta.glob('/src/global.css', {
  query: '?raw',
  import: 'default',
  eager: true,
}) as Record<string, string>

const DSW_CONSUMERS = import.meta.glob(
  ['/src/**/*.{css,ts,tsx}', '/vendor/**/*.{css,ts,tsx}', '!/**/*.test.{ts,tsx}'],
  { query: '?raw', import: 'default', eager: true },
) as Record<string, string>

describe('WebUI static & vendor architecture invariants', () => {
  it('UPSTREAM.md "## Vendored trees" table documents every vendor/<dir> directory', () => {
    const vendorDirs = Array.from(
      new Set(
        Object.keys(VENDOR_ALL_FILES)
          .map((p) => {
            const parts = p.split('/')
            return parts.length >= 4 ? parts[2] : undefined
          })
          .filter((d): d is string => Boolean(d)),
      ),
    ).sort()

    const upstreamMd = UPSTREAM_MD['/UPSTREAM.md'] ?? ''
    const tableStart = upstreamMd.indexOf('## Vendored trees')
    const nextHeadingOffset = upstreamMd.slice(tableStart + 1).search(/\n##+ /)
    const tableEnd = nextHeadingOffset >= 0 ? tableStart + 1 + nextHeadingOffset : upstreamMd.length
    const tableSection = upstreamMd.slice(tableStart, tableEnd)

    const documentedDirs = Array.from(
      tableSection.matchAll(/^\|\s*`vendor\/([^/`]+)\//gm),
      (m: RegExpExecArray) => m[1] ?? '',
    ).filter(Boolean)
    const uniqueDocumented = Array.from(new Set(documentedDirs)).sort()

    expect(uniqueDocumented).toEqual(vendorDirs)
  })

  it('app views in src/ never render raw <select> controls (must use @primitives Menu)', () => {
    const offenders = Object.entries(SRC_TSX_FILES)
      .filter(([, content]) => /<select[\s>]/.test(content))
      .map(([path]) => path)
    expect(offenders).toEqual([])
  })

  it('token capture in src/api/token.ts never persists tokens into localStorage', () => {
    const tokenSource = (TOKEN_TS['/src/api/token.ts'] ?? '')
      .replace(/\/\*[\s\S]*?\*\//g, '')
      .replace(/\/\/.*$/gm, '')
    expect(tokenSource).not.toMatch(/\blocalStorage\b/)
  })

  it('src/ outside src/api/client.ts does not bypass bearer auth with raw global fetch()', () => {
    const offenders = Object.entries(SRC_PROD_FILES)
      .filter(([, raw]) => {
        const stripped = raw
          .replace(/\/\*[\s\S]*?\*\//g, '')
          .replace(/\/\/.*$/gm, '')
        return /\bfetch\s*\(/.test(stripped)
      })
      .map(([path]) => path)
    expect(offenders).toEqual([])
  })

  it('theme storage key stays synchronized between index.html inline bootstrap and src/theme.ts', () => {
    expect(INDEX_HTML['/index.html'] ?? '').toContain('webui-theme')
    expect(THEME_TS['/src/theme.ts'] ?? '').toContain("'webui-theme'")
  })

  it('brand SVGs stay flat and use only the adopted palette', () => {
    const palette = new Set(['#EC3431', '#16181A', '#F6F6F4', '#FFFFFF'])
    const svgs = Object.entries(BRAND_SVGS)
    expect(svgs.length).toBeGreaterThan(0)
    for (const [path, raw] of svgs) {
      const markup = raw.replace(/<!--[\s\S]*?-->/g, '')
      expect(markup, path).not.toMatch(/<(?:linearGradient|radialGradient|filter|fe[A-Z]\w*)\b/)
      const colors = Array.from(markup.matchAll(/#[0-9a-fA-F]{3,8}\b/g), (m) => m[0].toUpperCase())
      expect(colors.filter((c) => !palette.has(c)), path).toEqual([])
    }
  })

  it('every var(--dsw-*) resolves to a theme sheet, the global shims, or a same-file declaration', () => {
    const stripComments = (raw: string) =>
      raw.replace(/\/\*[\s\S]*?\*\//g, '').replace(/(^|[^:'"])\/\/.*$/gm, '$1')
    const declared = (raw: string) =>
      new Set(Array.from(stripComments(raw).matchAll(/(--dsw-[\w-]+)\s*:/g), (m) => m[1] ?? ''))

    const shared = new Set<string>()
    for (const raw of [...Object.values(THEME_SHEETS), ...Object.values(GLOBAL_CSS)]) {
      declared(raw).forEach((token) => shared.add(token))
    }
    expect(shared.size).toBeGreaterThan(100)

    const offenders: string[] = []
    for (const [path, raw] of Object.entries(DSW_CONSUMERS)) {
      const local = declared(raw)
      for (const m of stripComments(raw).matchAll(/var\(\s*(--dsw-[\w-]+)/g)) {
        const token = m[1] ?? ''
        if (!shared.has(token) && !local.has(token)) offenders.push(`${path}: ${token}`)
      }
    }
    // Fix by picking an existing --dsw-* token, or by vendoring the upstream definition into
    // vendor/theme/styles/; a token upstream itself never defines gets a documented src/global.css shim.
    expect([...new Set(offenders)]).toEqual([])
  })

  it('app views in src/ never call blocking browser dialogs (window.alert/confirm/prompt)', () => {
    const offenders = Object.entries(SRC_PROD_FILES)
      .filter(([, raw]) => {
        const stripped = raw
          .replace(/\/\*[\s\S]*?\*\//g, '')
          .replace(/\/\/.*$/gm, '')
        return /\bwindow\.(?:alert|confirm|prompt)\s*\(/.test(stripped)
      })
      .map(([path]) => path)
    expect(offenders).toEqual([])
  })
})
