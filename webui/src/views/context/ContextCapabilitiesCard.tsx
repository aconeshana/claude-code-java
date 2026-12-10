import { useEffect, useMemo, useState, type ChangeEvent, type DragEvent, type ReactElement, type ReactNode } from 'react'
import clsx from 'clsx'
import { Button, IconSearchOutline16, Input, Switch, Tag } from '@primitives'
import { CAT_COLOR } from '@dsh-context/client/categories'
import type { ViewKit } from '@dsh-context/client/viewkit'
import type {
  BuiltInToolCapability,
  CapabilityMoveScope,
  McpServerCapability,
  McpToolCapability,
  ModelProtocol,
  SkillCapability,
} from '../../api/types'
import { useCapabilities } from '../../store/capabilities'
import { useSessionContext } from '../../store/sessionContext'
import { CapabilityMoveModal, type CapabilityMoveRequest } from './CapabilityMoveModal'
import css from './ContextCapabilitiesCard.module.css'

type GroupId = 'tool' | 'skill' | 'mcp'
type MovableGroup = 'skill' | 'mcp'

/**
 * Lanes are the config scopes an item can live in. The writable ones are always
 * shown, empty or not, because they are where a dragged item can be dropped;
 * read-only sources (managed, bundled, plugin, enterprise, dynamic…) only appear
 * when something lives there.
 */
const WRITABLE_LANES: Readonly<Record<MovableGroup, readonly CapabilityMoveScope[]>> = {
  skill: ['user', 'project'],
  mcp: ['user', 'project', 'local'],
}

/** Where each writable lane is stored, shown beside its name. */
const LANE_PATH: Readonly<Record<MovableGroup, Readonly<Partial<Record<string, string>>>>> = {
  skill: { user: '~/.claude/skills', project: '.claude/skills' },
  mcp: { user: '~/.claude.json', project: '.mcp.json', local: '~/.claude.json · projects' },
}

function DragGripIcon({ visible }: { readonly visible: boolean }): ReactElement {
  return (
    <span
      className={clsx(css.dragGrip, !visible && css.dragGripHidden)}
      aria-hidden="true"
      data-testid="caps-drag-grip"
    >
      <svg width="10" height="14" viewBox="0 0 10 14" fill="currentColor">
        <circle cx="2.5" cy="2.5" r="1.15" />
        <circle cx="7.5" cy="2.5" r="1.15" />
        <circle cx="2.5" cy="7" r="1.15" />
        <circle cx="7.5" cy="7" r="1.15" />
        <circle cx="2.5" cy="11.5" r="1.15" />
        <circle cx="7.5" cy="11.5" r="1.15" />
      </svg>
    </span>
  )
}

function intoLanes<T>(
  group: MovableGroup,
  items: readonly T[],
  laneOf: (item: T) => string,
): ReadonlyArray<{ readonly lane: string; readonly items: readonly T[] }> {
  const byLane = new Map<string, T[]>()
  for (const lane of WRITABLE_LANES[group]) byLane.set(lane, [])
  for (const item of items) {
    const lane = laneOf(item)
    const bucket = byLane.get(lane)
    if (bucket !== undefined) bucket.push(item)
    else byLane.set(lane, [item])
  }
  return [...byLane.entries()].map(([lane, laneItems]) => ({ lane, items: laneItems }))
}

interface DragState {
  readonly group: MovableGroup
  readonly kind: 'skill' | 'mcp_server'
  readonly name: string
  readonly targets: readonly CapabilityMoveScope[]
}

type SelectedItem =
  | { readonly kind: 'tool'; readonly name: string }
  | { readonly kind: 'skill'; readonly name: string }
  | { readonly kind: 'mcp_server'; readonly name: string }
  | { readonly kind: 'mcp_tool'; readonly serverName: string; readonly fullName: string }

interface SchemaProperty {
  readonly name: string
  readonly typeLabel: string
  readonly required: boolean
  readonly description: string
}

function extractSchemaProperties(schema: Readonly<Record<string, unknown>> | undefined): readonly SchemaProperty[] {
  if (schema == null || typeof schema !== 'object') return []
  const propsRaw = schema['properties']
  if (propsRaw == null || typeof propsRaw !== 'object') return []
  const reqRaw = schema['required']
  const reqSet = new Set<string>(
    Array.isArray(reqRaw) ? reqRaw.filter((x): x is string => typeof x === 'string') : [],
  )
  const out: SchemaProperty[] = []
  for (const [propName, val] of Object.entries(propsRaw as Record<string, unknown>)) {
    if (val == null || typeof val !== 'object') continue
    const rec = val as Record<string, unknown>
    const rawType = rec['type']
    const typeLabel = typeof rawType === 'string'
      ? rawType
      : Array.isArray(rawType)
        ? rawType.join(' | ')
        : 'any'
    const desc = typeof rec['description'] === 'string' ? rec['description'] : ''
    out.push({
      name: propName,
      typeLabel,
      required: reqSet.has(propName),
      description: desc,
    })
  }
  return out
}

function protocolLabel(t: ViewKit['t'], protocol: ModelProtocol): string {
  switch (protocol) {
    case 'anthropic': return t('caps.protocol.anthropic')
    case 'chat': return t('caps.protocol.chat')
    case 'responses': return t('caps.protocol.responses')
    case 'gemini': return t('caps.protocol.gemini')
  }
}

export function ContextCapabilitiesCard({
  sessionId,
  kit,
}: {
  sessionId: string | null
  kit: ViewKit
}): ReactElement | null {
  const { t, fmt } = kit
  const key = sessionId ?? ''
  const capabilities = useCapabilities((s) => s.bySession[key] ?? null)
  const pendingKeys = useCapabilities((s) => s.pendingKeys)
  const lastError = useCapabilities((s) => s.lastError)
  const refresh = useCapabilities((s) => s.refresh)
  const toggle = useCapabilities((s) => s.toggle)

  // Re-fetch automatically when sessionId or the session's selected model changes.
  const activeSelectedModel = useSessionContext((s) =>
    s.sessionId === sessionId ? (s.selection?.current ?? '') : '')
  useEffect(() => {
    void refresh(sessionId)
  }, [sessionId, activeSelectedModel, refresh])

  const [groupQueries, setGroupQueries] = useState<Readonly<Record<GroupId, string>>>({
    tool: '',
    skill: '',
    mcp: '',
  })
  const [openGroups, setOpenGroups] = useState<Readonly<Record<GroupId, boolean>>>({
    tool: false,
    skill: false,
    mcp: false,
  })
  const [openMcpServers, setOpenMcpServers] = useState<Readonly<Record<string, boolean>>>({})
  const [selected, setSelected] = useState<SelectedItem | null>(null)
  const [dragging, setDragging] = useState<DragState | null>(null)
  const [dropLane, setDropLane] = useState<string | null>(null)
  const [moveRequest, setMoveRequest] = useState<CapabilityMoveRequest | null>(null)

  const toolNeedle = groupQueries.tool.trim().toLowerCase()
  const skillNeedle = groupQueries.skill.trim().toLowerCase()
  const mcpNeedle = groupQueries.mcp.trim().toLowerCase()

  const setGroupQuery = (g: GroupId, value: string): void => {
    setGroupQueries((prev) => ({ ...prev, [g]: value }))
  }

  const filteredTools = useMemo<readonly BuiltInToolCapability[]>(() => {
    if (capabilities === null) return []
    if (toolNeedle === '') return capabilities.tools
    return capabilities.tools.filter((item) =>
      item.name.toLowerCase().includes(toolNeedle) || item.description.toLowerCase().includes(toolNeedle))
  }, [capabilities, toolNeedle])

  const filteredSkills = useMemo<readonly SkillCapability[]>(() => {
    if (capabilities === null) return []
    if (skillNeedle === '') return capabilities.skills
    return capabilities.skills.filter((item) =>
      item.name.toLowerCase().includes(skillNeedle)
      || item.description.toLowerCase().includes(skillNeedle)
      || item.source.toLowerCase().includes(skillNeedle))
  }, [capabilities, skillNeedle])

  const filteredMcpServers = useMemo<readonly McpServerCapability[]>(() => {
    if (capabilities === null) return []
    if (mcpNeedle === '') return capabilities.mcp_servers
    const out: McpServerCapability[] = []
    for (const srv of capabilities.mcp_servers) {
      const serverMatch = srv.name.toLowerCase().includes(mcpNeedle)
        || srv.instructions.toLowerCase().includes(mcpNeedle)
      const matchingTools = srv.tools.filter((mt) =>
        mt.name.toLowerCase().includes(mcpNeedle)
        || mt.full_name.toLowerCase().includes(mcpNeedle)
        || mt.description.toLowerCase().includes(mcpNeedle))
      if (serverMatch) {
        out.push(srv)
      } else if (matchingTools.length > 0) {
        out.push({ ...srv, tools: matchingTools })
      }
    }
    return out
  }, [capabilities, mcpNeedle])

  // Auto-select the first available item once capabilities load if nothing is selected yet.
  useEffect(() => {
    if (selected !== null || capabilities === null) return
    if (capabilities.tools.length > 0) {
      setSelected({ kind: 'tool', name: capabilities.tools[0].name })
    } else if (capabilities.skills.length > 0) {
      setSelected({ kind: 'skill', name: capabilities.skills[0].name })
    } else if (capabilities.mcp_servers.length > 0) {
      setSelected({ kind: 'mcp_server', name: capabilities.mcp_servers[0].name })
    }
  }, [capabilities, selected])

  if (capabilities === null) return null

  const isPending = (kind: string, name: string, serverName?: string): boolean =>
    pendingKeys[`${key}:${kind}:${serverName ?? ''}:${name}`] === true

  const toggleGroup = (g: GroupId): void => {
    setOpenGroups((prev) => ({ ...prev, [g]: !prev[g] }))
  }

  const toggleMcpExpand = (serverName: string): void => {
    setOpenMcpServers((prev) => ({ ...prev, [serverName]: !(prev[serverName] ?? true) }))
  }

  const toolEnabledCount = capabilities.tools.filter((x) => x.session_enabled).length
  const toolTotalTokens = capabilities.tools.reduce((acc, x) => acc + x.tokens, 0)
  const skillEnabledCount = capabilities.skills.filter((x) => x.session_enabled).length
  const skillTotalTokens = capabilities.skills.reduce((acc, x) => acc + x.tokens, 0)
  const mcpEnabledCount = capabilities.mcp_servers.filter((x) => x.session_enabled).length
  const mcpTotalTokens = capabilities.mcp_servers.reduce((acc, x) => acc + x.tokens, 0)

  const endDrag = (): void => {
    setDragging(null)
    setDropLane(null)
  }

  const dragProps = (drag: DragState): Record<string, unknown> => drag.targets.length === 0 ? {} : {
    draggable: true,
    onDragStart: (ev: DragEvent<HTMLElement>) => {
      // Firefox starts no drag without data; the payload itself is unused.
      ev.dataTransfer?.setData('text/plain', drag.name)
      if (ev.dataTransfer) ev.dataTransfer.effectAllowed = 'move'
      setDragging(drag)
    },
    onDragEnd: endDrag,
  }

  const renderLane = (group: MovableGroup, lane: string, count: number, body: ReactNode): ReactElement => {
    const laneId = `${group}:${lane}`
    const canDrop = dragging !== null && dragging.group === group
      && (dragging.targets as readonly string[]).includes(lane)
    const writable = (WRITABLE_LANES[group] as readonly string[]).includes(lane)
    const path = LANE_PATH[group][lane]
    return (
      <div
        key={laneId}
        className={clsx(
          css.lane,
          canDrop && css.laneDroppable,
          canDrop && dropLane === laneId && css.laneOver,
        )}
        data-testid={`caps-lane-${group}-${lane}`}
        onDragOver={(ev) => {
          if (!canDrop) return
          ev.preventDefault()
          if (ev.dataTransfer) ev.dataTransfer.dropEffect = 'move'
          setDropLane(laneId)
        }}
        onDragLeave={(ev) => {
          if (ev.currentTarget.contains(ev.relatedTarget as Node | null)) return
          setDropLane((prev) => (prev === laneId ? null : prev))
        }}
        onDrop={(ev) => {
          if (!canDrop || dragging === null) return
          ev.preventDefault()
          setMoveRequest({ kind: dragging.kind, name: dragging.name, target: lane as CapabilityMoveScope })
          endDrag()
        }}
      >
        <div className={css.laneHead} title={writable ? undefined : t('caps.lane.locked')}>
          <span className={css.laneName}>{t(`caps.scope.${lane}`)}</span>
          {path !== undefined ? <span className={css.lanePath}>{path}</span> : null}
          <span className={css.laneCount}>{count}</span>
        </div>
        {count === 0
          ? <div className={css.laneEmpty}>{canDrop ? t('caps.lane.drop') : t('caps.lane.empty')}</div>
          : body}
      </div>
    )
  }

  const renderMoveButtons = (
    kind: 'skill' | 'mcp_server',
    name: string,
    targets: readonly CapabilityMoveScope[],
  ): ReactElement | null => targets.length === 0 ? null : (
    <div className={css.moveRow}>
      {targets.map((target) => (
        <Button
          key={target}
          size="sm"
          variant="outline"
          data-testid={`caps-move-${target}`}
          onClick={() => { setMoveRequest({ kind, name, target }) }}
        >
          {t('caps.move.to', { scope: t(`caps.scope.${target}`) })}
        </Button>
      ))}
    </div>
  )

  const renderDetailPane = (): ReactElement => {
    if (selected === null) {
      return <div className={css.detailEmpty}>{t('caps.detail.empty')}</div>
    }

    if (selected.kind === 'tool') {
      const item = capabilities.tools.find((x) => x.name === selected.name)
      if (item === undefined) return <div className={css.detailEmpty}>{t('caps.detail.empty')}</div>
      const params = extractSchemaProperties(item.input_schema)
      const checked = item.session_enabled
      const overridden = item.session_enabled !== item.default_enabled
      return (
        <>
          <div className="lc-ts-card" data-testid="caps-detail-card">
            <div className="lc-ts-card-head">
              <b className="lc-ts-call-name" title={item.name}>{item.name}</b>
              <span className="lc-ts-card-right">
                <span className="lc-ts-card-meta">~{fmt(item.tokens)} tokens</span>
                <Switch
                  checked={checked}
                  disabled={item.kernel || isPending('tool', item.name)}
                  label={`${item.name}`}
                  title={item.kernel ? t('caps.kernelLock') : undefined}
                  onChange={(next) => {
                    void toggle({ sessionId, kind: 'tool', name: item.name, enabled: next })
                  }}
                />
              </span>
            </div>
            <div className={css.detailHeaderMeta}>
              <Tag tone={item.kernel ? 'solid' : item.delivery_mode === 'prefix_eager' ? 'info' : item.delivery_mode === 'progressive_deferred' ? 'success' : 'neutral'}>
                {item.kernel
                  ? t('caps.badge.kernel')
                  : item.delivery_mode === 'prefix_eager'
                    ? t('caps.badge.eager')
                    : item.delivery_mode === 'progressive_deferred'
                      ? t('caps.badge.deferred')
                      : t('caps.badge.disabled')}
              </Tag>
              {overridden ? <Tag tone="warning">{t('caps.badge.overridden')}</Tag> : null}
              <span>
                {t('caps.detail.defaultState', {
                  state: item.default_enabled ? t('caps.state.on') : t('caps.state.off'),
                })}
              </span>
            </div>
            <pre className="lc-ts-desc-body">
              {item.description !== '' ? item.description : t('caps.detail.noDesc')}
            </pre>
          </div>
          <div className="lc-ts-card">
            <div className="lc-ts-card-head">
              <b>{t('caps.detail.params')}</b>
              <span className="lc-ts-card-count">{params.length}</span>
            </div>
            {params.length === 0
              ? <div className="lc-ts-params-empty">{t('caps.detail.noParams')}</div>
              : params.map((p) => (
                <div key={p.name} className="lc-ts-param-row">
                  <span className="lc-ts-param-name" title={p.name}>{p.name}</span>
                  <span className="lc-ts-param-type">{p.typeLabel}</span>
                  <span className={p.required ? 'lc-ts-param-req' : 'lc-ts-param-req-off'}>
                    {p.required ? '✓' : '·'}
                  </span>
                  {p.description !== '' ? <span className="lc-ts-param-desc">{p.description}</span> : null}
                </div>
              ))}
          </div>
        </>
      )
    }

    if (selected.kind === 'skill') {
      const item = capabilities.skills.find((x) => x.name === selected.name)
      if (item === undefined) return <div className={css.detailEmpty}>{t('caps.detail.empty')}</div>
      const checked = item.session_enabled
      const overridden = item.session_enabled !== item.default_enabled
      return (
        <div className="lc-ts-card" data-testid="caps-detail-card">
          <div className="lc-ts-card-head">
            <b className="lc-ts-call-name" title={item.name}>{item.name}</b>
            <span className="lc-ts-card-right">
              <span className="lc-ts-card-meta">~{fmt(item.tokens)} tokens</span>
              <Switch
                checked={checked}
                disabled={isPending('skill', item.name)}
                label={`${item.name}`}
                onChange={(next) => {
                  void toggle({ sessionId, kind: 'skill', name: item.name, enabled: next })
                }}
              />
            </span>
          </div>
          <div className={css.detailHeaderMeta}>
            <Tag tone="info">{t(`caps.scope.${item.source}`)}</Tag>
            {!item.protocol_visible ? <Tag tone="neutral">{t('caps.badge.hidden')}</Tag> : null}
            {overridden ? <Tag tone="warning">{t('caps.badge.overridden')}</Tag> : null}
            <span>
              {t('caps.detail.defaultState', {
                state: item.default_enabled ? t('caps.state.on') : t('caps.state.off'),
              })}
            </span>
          </div>
          {renderMoveButtons('skill', item.name, item.move_targets)}
          <pre className="lc-ts-desc-body">
            {item.description !== '' ? item.description : t('caps.detail.noDesc')}
          </pre>
        </div>
      )
    }

    if (selected.kind === 'mcp_server') {
      const srv = capabilities.mcp_servers.find((x) => x.name === selected.name)
      if (srv === undefined) return <div className={css.detailEmpty}>{t('caps.detail.empty')}</div>
      const checked = srv.session_enabled
      const overridden = srv.session_enabled !== srv.default_enabled
      return (
        <>
          <div className="lc-ts-card" data-testid="caps-detail-card">
            <div className="lc-ts-card-head">
              <b className="lc-ts-call-name" title={srv.name}>{srv.name}</b>
              <span className="lc-ts-card-right">
                <span className="lc-ts-card-meta">~{fmt(srv.tokens)} tokens</span>
                <Switch
                  checked={checked}
                  disabled={!srv.manageable || isPending('mcp_server', srv.name)}
                  label={`${srv.name}`}
                  onChange={(next) => {
                    void toggle({ sessionId, kind: 'mcp_server', name: srv.name, enabled: next })
                  }}
                />
              </span>
            </div>
            <div className={css.detailHeaderMeta}>
              <Tag tone={srv.status === 'connected' ? 'success' : srv.status === 'failed' ? 'danger' : 'neutral'}>
                {srv.status}
              </Tag>
              <Tag tone="outline">{srv.transport}</Tag>
              <Tag tone="outline">{t(`caps.scope.${srv.scope}`)}</Tag>
              {overridden ? <Tag tone="warning">{t('caps.badge.overridden')}</Tag> : null}
              <span>
                {t('caps.detail.defaultState', {
                  state: srv.default_enabled ? t('caps.state.on') : t('caps.state.off'),
                })}
              </span>
            </div>
            {renderMoveButtons('mcp_server', srv.name, srv.move_targets)}
            <pre className="lc-ts-desc-body">
              {srv.instructions !== ''
                ? srv.instructions
                : `${srv.name} (${srv.transport}) · ${srv.tools.length} tools`}
            </pre>
            {/* A bare "failed" tells the user nothing actionable, so the
                provider's recorded reason is shown verbatim when there is one. */}
            {srv.status === 'failed' && srv.error !== '' ? (
              <pre className={css.detailError} data-testid="caps-mcp-error">{srv.error}</pre>
            ) : null}
          </div>
          {srv.tools.length > 0 ? (
            <div className="lc-ts-card">
              <div className="lc-ts-card-head">
                <b>{t('caps.detail.mcpTools')}</b>
                <span className="lc-ts-card-count">{srv.tools.length}</span>
              </div>
              {srv.tools.map((mt) => (
                <div key={mt.full_name} className="lc-ts-param-row">
                  <span className="lc-ts-param-name" title={mt.name}>{mt.name}</span>
                  <span className="lc-ts-param-type">~{fmt(mt.tokens)}t</span>
                  <span className={mt.session_enabled ? 'lc-ts-param-req' : 'lc-ts-param-req-off'}>
                    {mt.session_enabled ? 'ON' : 'OFF'}
                  </span>
                  {mt.description !== '' ? <span className="lc-ts-param-desc">{mt.description}</span> : null}
                </div>
              ))}
            </div>
          ) : null}
        </>
      )
    }

    // mcp_tool
    const parentSrv = capabilities.mcp_servers.find((x) => x.name === selected.serverName)
    const mt: McpToolCapability | undefined = parentSrv?.tools.find((x) => x.full_name === selected.fullName)
    if (mt === undefined) return <div className={css.detailEmpty}>{t('caps.detail.empty')}</div>
    const params = extractSchemaProperties(mt.input_schema)
    const checked = mt.session_enabled
    const overridden = mt.session_enabled !== mt.default_enabled
    return (
      <>
        <div className="lc-ts-card" data-testid="caps-detail-card">
          <div className="lc-ts-card-head">
            <b className="lc-ts-call-name" title={mt.full_name}>{mt.full_name}</b>
            <span className="lc-ts-card-right">
              <span className="lc-ts-card-meta">~{fmt(mt.tokens)} tokens</span>
              <Switch
                checked={checked}
                disabled={isPending('mcp_tool', mt.full_name, mt.server_name)}
                label={`${mt.full_name}`}
                onChange={(next) => {
                  void toggle({
                    sessionId,
                    kind: 'mcp_tool',
                    name: mt.full_name,
                    serverName: mt.server_name,
                    enabled: next,
                  })
                }}
              />
            </span>
          </div>
          <div className={css.detailHeaderMeta}>
            <Tag tone="info">{mt.server_name}</Tag>
            <Tag tone="success">{t('caps.badge.deferred')}</Tag>
            {overridden ? <Tag tone="warning">{t('caps.badge.overridden')}</Tag> : null}
            <span>
              {t('caps.detail.defaultState', {
                state: mt.default_enabled ? t('caps.state.on') : t('caps.state.off'),
              })}
            </span>
          </div>
          <pre className="lc-ts-desc-body">
            {mt.description !== '' ? mt.description : t('caps.detail.noDesc')}
          </pre>
        </div>
        <div className="lc-ts-card">
          <div className="lc-ts-card-head">
            <b>{t('caps.detail.params')}</b>
            <span className="lc-ts-card-count">{params.length}</span>
          </div>
          {params.length === 0
            ? <div className="lc-ts-params-empty">{t('caps.detail.noParams')}</div>
            : params.map((p) => (
              <div key={p.name} className="lc-ts-param-row">
                <span className="lc-ts-param-name" title={p.name}>{p.name}</span>
                <span className="lc-ts-param-type">{p.typeLabel}</span>
                <span className={p.required ? 'lc-ts-param-req' : 'lc-ts-param-req-off'}>
                  {p.required ? '✓' : '·'}
                </span>
                {p.description !== '' ? <span className="lc-ts-param-desc">{p.description}</span> : null}
              </div>
            ))}
        </div>
      </>
    )
  }

  const toolGroupOpen = openGroups.tool
  const skillGroupOpen = openGroups.skill
  const mcpGroupOpen = openGroups.mcp

  return (
    <div className={clsx('lc-card', css.card)} data-testid="context-capabilities-card">
      <div className="lc-card-title">
        <span className="lc-card-title-text">{t('caps.title')}</span>
        <Tag tone="info" className="lc-cap-proto">
          {protocolLabel(t, capabilities.protocol)}
          {capabilities.model !== '' ? ` · ${capabilities.model}` : ''}
        </Tag>
        {capabilities.saved_tokens > 0 ? (
          <Tag tone="success">{t('caps.saved', { n: fmt(capabilities.saved_tokens) })}</Tag>
        ) : null}
      </div>

      {lastError !== null ? <div className={css.errorBanner}>{lastError}</div> : null}

      <div className={css.splitPane}>
        <div className={clsx('lc-br-cats', css.leftTree)} style={{ marginTop: 0 }}>
          {/* 1. Built-in Tools Group */}
          <div className={clsx('lc-br-cat', capabilities.tools.length === 0 && 'lc-br-cat-empty')}>
            <button
              type="button"
              className={clsx('lc-br-cat-row', toolGroupOpen && 'lc-br-cat-open')}
              data-testid="caps-group-tool"
              onClick={() => { toggleGroup('tool') }}
            >
              <span className={clsx('lc-br-chev', toolGroupOpen && 'lc-br-chev-on')} />
              <i style={{ backgroundColor: CAT_COLOR.tool }} />
              <span className="lc-br-count-grp">
                <span className="lc-br-cat-label">{t('caps.group.tool')}</span>
                <span className="lc-br-cat-count">{toolEnabledCount}/{capabilities.tools.length}</span>
              </span>
              <span className="lc-br-tokens">~{fmt(toolTotalTokens)}</span>
            </button>
            {toolGroupOpen ? (
              <div className="lc-br-body">
                <div className={css.groupSearchRow} data-testid="caps-search-tool">
                  <Input
                    icon={<IconSearchOutline16 size={14} />}
                    className={css.groupSearchInput}
                    value={groupQueries.tool}
                    placeholder={t('caps.search.tool')}
                    aria-label={t('caps.search.tool')}
                    onChange={(ev: ChangeEvent<HTMLInputElement>) => { setGroupQuery('tool', ev.target.value) }}
                  />
                </div>
                <div className={css.groupScrollList} data-testid="caps-scroll-tool">
                {filteredTools.length === 0 ? (
                  <div className={css.groupEmpty}>{t('caps.lane.empty')}</div>
                ) : filteredTools.map((tool) => {
                  const isSel = selected?.kind === 'tool' && selected.name === tool.name
                  const checked = tool.session_enabled
                  const overridden = tool.session_enabled !== tool.default_enabled
                  return (
                    <div
                      key={tool.name}
                      className={clsx(css.itemRow, isSel && css.itemRowSelected)}
                      data-testid={`caps-tool-row-${tool.name}`}
                    >
                      <button
                        type="button"
                        className={css.itemSelectBtn}
                        onClick={() => { setSelected({ kind: 'tool', name: tool.name }) }}
                      >
                        <span className={clsx(css.itemName, !checked && css.itemNameMuted)} title={tool.name}>
                          {tool.name}
                        </span>
                        {tool.kernel ? <Tag tone="quiet">{t('caps.badge.kernel')}</Tag> : null}
                        {overridden ? <Tag tone="warning">{t('caps.badge.overridden')}</Tag> : null}
                      </button>
                      <span className={css.itemMeta}>
                        <span className={css.tokensLabel}>~{fmt(tool.tokens)}</span>
                        <Switch
                          checked={checked}
                          disabled={tool.kernel || isPending('tool', tool.name)}
                          label={`${tool.name}`}
                          title={tool.kernel ? t('caps.kernelLock') : undefined}
                          onChange={(next) => {
                            setSelected({ kind: 'tool', name: tool.name })
                            void toggle({ sessionId, kind: 'tool', name: tool.name, enabled: next })
                          }}
                        />
                      </span>
                    </div>
                  )
                })}
                </div>
              </div>
            ) : null}
          </div>

          {/* 2. Skills Group */}
          <div className={clsx('lc-br-cat', capabilities.skills.length === 0 && 'lc-br-cat-empty')}>
            <button
              type="button"
              className={clsx('lc-br-cat-row', skillGroupOpen && 'lc-br-cat-open')}
              data-testid="caps-group-skill"
              onClick={() => { toggleGroup('skill') }}
            >
              <span className={clsx('lc-br-chev', skillGroupOpen && 'lc-br-chev-on')} />
              <i style={{ backgroundColor: CAT_COLOR.skill }} />
              <span className="lc-br-count-grp">
                <span className="lc-br-cat-label">{t('caps.group.skill')}</span>
                <span className="lc-br-cat-count">{skillEnabledCount}/{capabilities.skills.length}</span>
              </span>
              <span className="lc-br-tokens">~{fmt(skillTotalTokens)}</span>
            </button>
            {skillGroupOpen ? (
              <div className="lc-br-body">
                <div className={css.groupSearchRow} data-testid="caps-search-skill">
                  <Input
                    icon={<IconSearchOutline16 size={14} />}
                    className={css.groupSearchInput}
                    value={groupQueries.skill}
                    placeholder={t('caps.search.skill')}
                    aria-label={t('caps.search.skill')}
                    onChange={(ev: ChangeEvent<HTMLInputElement>) => { setGroupQuery('skill', ev.target.value) }}
                  />
                </div>
                <div className={css.groupScrollList} data-testid="caps-scroll-skill">
                {(() => {
                  const visibleSkillLanes = intoLanes('skill', filteredSkills, (sk) => sk.source)
                    .filter((l) => l.items.length > 0 || skillNeedle === '' || dragging !== null)
                  if (visibleSkillLanes.length === 0) {
                    return <div className={css.groupEmpty}>{t('caps.lane.empty')}</div>
                  }
                  return visibleSkillLanes.map(({ lane, items }) => renderLane('skill', lane, items.length, items.map((sk) => {
                  const isSel = selected?.kind === 'skill' && selected.name === sk.name
                  const checked = sk.session_enabled
                  const overridden = sk.session_enabled !== sk.default_enabled
                  return (
                    <div
                      key={sk.name}
                      className={clsx(css.itemRow, css.itemRowCard, isSel && css.itemRowSelected,
                        sk.move_targets.length > 0 && css.itemRowMovable)}
                      data-testid={`caps-skill-row-${sk.name}`}
                      {...dragProps({ group: 'skill', kind: 'skill', name: sk.name, targets: sk.move_targets })}
                    >
                      <DragGripIcon visible={sk.move_targets.length > 0} />
                      <button
                        type="button"
                        className={css.itemSelectBtn}
                        onClick={() => { setSelected({ kind: 'skill', name: sk.name }) }}
                      >
                        <span className={clsx(css.itemName, !checked && css.itemNameMuted)} title={sk.name}>
                          {sk.name}
                        </span>
                        {overridden ? <Tag tone="warning">{t('caps.badge.overridden')}</Tag> : null}
                      </button>
                      <span className={css.itemMeta}>
                        <span className={css.tokensLabel}>~{fmt(sk.tokens)}</span>
                        <Switch
                          checked={checked}
                          disabled={isPending('skill', sk.name)}
                          label={`${sk.name}`}
                          onChange={(next) => {
                            setSelected({ kind: 'skill', name: sk.name })
                            void toggle({ sessionId, kind: 'skill', name: sk.name, enabled: next })
                          }}
                        />
                      </span>
                    </div>
                  )
                })))
                })()}
                </div>
              </div>
            ) : null}
          </div>

          {/* 3. MCP Servers & Tools Group */}
          <div className={clsx('lc-br-cat', capabilities.mcp_servers.length === 0 && 'lc-br-cat-empty')}>
            <button
              type="button"
              className={clsx('lc-br-cat-row', mcpGroupOpen && 'lc-br-cat-open')}
              data-testid="caps-group-mcp"
              onClick={() => { toggleGroup('mcp') }}
            >
              <span className={clsx('lc-br-chev', mcpGroupOpen && 'lc-br-chev-on')} />
              <i style={{ backgroundColor: CAT_COLOR.inject }} />
              <span className="lc-br-count-grp">
                <span className="lc-br-cat-label">{t('caps.group.mcp')}</span>
                <span className="lc-br-cat-count">{mcpEnabledCount}/{capabilities.mcp_servers.length}</span>
              </span>
              <span className="lc-br-tokens">~{fmt(mcpTotalTokens)}</span>
            </button>
            {mcpGroupOpen ? (
              <div className="lc-br-body">
                <div className={css.groupSearchRow} data-testid="caps-search-mcp">
                  <Input
                    icon={<IconSearchOutline16 size={14} />}
                    className={css.groupSearchInput}
                    value={groupQueries.mcp}
                    placeholder={t('caps.search.mcp')}
                    aria-label={t('caps.search.mcp')}
                    onChange={(ev: ChangeEvent<HTMLInputElement>) => { setGroupQuery('mcp', ev.target.value) }}
                  />
                </div>
                <div className={css.groupScrollList} data-testid="caps-scroll-mcp">
                {(() => {
                  const visibleMcpLanes = intoLanes('mcp', filteredMcpServers, (srv) => srv.scope)
                    .filter((l) => l.items.length > 0 || mcpNeedle === '' || dragging !== null)
                  if (visibleMcpLanes.length === 0) {
                    return <div className={css.groupEmpty}>{t('caps.lane.empty')}</div>
                  }
                  return visibleMcpLanes.map(({ lane, items }) => renderLane('mcp', lane, items.length, items.map((srv) => {
                  const isSrvSel = selected?.kind === 'mcp_server' && selected.name === srv.name
                  const srvChecked = srv.session_enabled
                  const srvOverridden = srv.session_enabled !== srv.default_enabled
                  const srvOpen = openMcpServers[srv.name] ?? true
                  const hasTools = srv.tools.length > 0
                  const activateServerRow = (): void => {
                    setSelected({ kind: 'mcp_server', name: srv.name })
                    if (hasTools) toggleMcpExpand(srv.name)
                  }
                  return (
                    <div key={srv.name}>
                      <div
                        className={clsx(css.itemRow, css.itemRowCard, isSrvSel && css.itemRowSelected,
                          srv.move_targets.length > 0 && css.itemRowMovable)}
                        data-testid={`caps-mcp-server-row-${srv.name}`}
                        onClick={activateServerRow}
                        {...dragProps({ group: 'mcp', kind: 'mcp_server', name: srv.name, targets: srv.move_targets })}
                      >
                        <DragGripIcon visible={srv.move_targets.length > 0} />
                        <button
                          type="button"
                          className={css.itemSelectBtn}
                          aria-expanded={hasTools ? srvOpen : undefined}
                          onClick={(event) => {
                            event.stopPropagation()
                            activateServerRow()
                          }}
                        >
                          <span className={clsx(css.itemName, !srvChecked && css.itemNameMuted)} title={srv.name}>
                            {srv.name}
                          </span>
                          {/* `Tag` takes no `title`, and vendored primitives are not edited in
                              place, so the reason rides a wrapper that the row already
                              tolerates as a flex item. */}
                          <span title={srv.status === 'failed' && srv.error !== '' ? srv.error : undefined}>
                            <Tag tone={srv.status === 'connected' ? 'success' : srv.status === 'failed' ? 'danger' : 'neutral'}>
                              {srv.status}
                            </Tag>
                          </span>
                          {srvOverridden ? <Tag tone="warning">{t('caps.badge.overridden')}</Tag> : null}
                        </button>
                        <span className={css.itemMeta}>
                          <span className={css.tokensLabel}>
                            {hasTools ? `${srv.tools.length} · ` : ''}~{fmt(srv.tokens)}
                          </span>
                          {hasTools ? (
                            <span className={css.itemExpandChev} aria-hidden="true">
                              <span className={clsx('lc-br-chev', srvOpen && 'lc-br-chev-on')} />
                            </span>
                          ) : null}
                          <span onClick={(event) => { event.stopPropagation() }}>
                            <Switch
                              checked={srvChecked}
                              disabled={!srv.manageable || isPending('mcp_server', srv.name)}
                              label={`${srv.name}`}
                              onChange={(next) => {
                                setSelected({ kind: 'mcp_server', name: srv.name })
                                void toggle({ sessionId, kind: 'mcp_server', name: srv.name, enabled: next })
                              }}
                            />
                          </span>
                        </span>
                      </div>
                      {srvOpen && srv.tools.length > 0 ? (
                        <div className={css.nestedMcpTools}>
                          {srv.tools.map((mt) => {
                            const isMtSel = selected?.kind === 'mcp_tool' && selected.fullName === mt.full_name
                            const mtChecked = mt.session_enabled
                            const mtOverridden = mt.session_enabled !== mt.default_enabled
                            return (
                              <div
                                key={mt.full_name}
                                className={clsx(css.itemRow, isMtSel && css.itemRowSelected)}
                                data-testid={`caps-mcp-tool-row-${mt.full_name}`}
                              >
                                <button
                                  type="button"
                                  className={css.itemSelectBtn}
                                  onClick={() => {
                                    setSelected({
                                      kind: 'mcp_tool',
                                      serverName: srv.name,
                                      fullName: mt.full_name,
                                    })
                                  }}
                                >
                                  <span className={clsx(css.itemName, !mtChecked && css.itemNameMuted)} title={mt.name}>
                                    {mt.name}
                                  </span>
                                  {mtOverridden ? <Tag tone="warning">{t('caps.badge.overridden')}</Tag> : null}
                                </button>
                                <span className={css.itemMeta}>
                                  <span className={css.tokensLabel}>~{fmt(mt.tokens)}</span>
                                  <Switch
                                    checked={mtChecked}
                                    disabled={isPending('mcp_tool', mt.full_name, srv.name)}
                                    label={`${mt.full_name}`}
                                    onChange={(next) => {
                                      setSelected({
                                        kind: 'mcp_tool',
                                        serverName: srv.name,
                                        fullName: mt.full_name,
                                      })
                                      void toggle({
                                        sessionId,
                                        kind: 'mcp_tool',
                                        name: mt.full_name,
                                        serverName: srv.name,
                                        enabled: next,
                                      })
                                    }}
                                  />
                                </span>
                              </div>
                            )
                          })}
                        </div>
                      ) : null}
                    </div>
                  )
                })))
                })()}
                </div>
              </div>
            ) : null}
          </div>
        </div>

        <div className={css.rightDetail}>
          {renderDetailPane()}
        </div>
      </div>
      <CapabilityMoveModal
        sessionId={sessionId}
        request={moveRequest}
        kit={kit}
        onClose={() => { setMoveRequest(null) }}
      />
    </div>
  )
}
