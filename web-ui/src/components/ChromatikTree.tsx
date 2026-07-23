import { useMemo, useState, type ReactNode } from 'react';
import type { ChromatikParam, ChromatikParamsResponse } from '../api';
import {
  buildMacroChannels,
  buildMacroGroups,
  buildParamTree,
  computeFilterMatches,
  mergeChain,
  paramCategory,
  paramMatchesFilter,
  type MacroChannelNode,
  type MacroGroup,
  type ParamCategory,
  type ParamNode,
} from '../paramTree';

interface Props {
  chromatikEnabled: boolean;
  paramsCache: ChromatikParamsResponse | 'unreachable' | null;
  onRefresh: () => void;
  onBindParam: (oscAddress: string) => void;
  selectedCoord: string | null;
  selectedCoordLabel: string | null;
  onClearSelection: () => void;
}

type Row =
  | { kind: 'param'; key: string; param: ChromatikParam; depth: number }
  | { kind: 'tree'; key: string; names: string[]; target: ParamNode; depth: number; expanded: boolean };

type MacroRow =
  | { kind: 'channel'; key: string; channel: MacroChannelNode; expanded: boolean }
  | { kind: 'group'; key: string; group: MacroGroup; expanded: boolean }
  | { kind: 'param'; key: string; param: ChromatikParam };

type Mode = 'macros' | 'all';

const CATEGORY_CHIPS: { category: ParamCategory; label: string }[] = [
  { category: 'knob', label: 'Knobs' },
  { category: 'trigger', label: 'Triggers' },
  { category: 'enum', label: 'Enums & selectors' },
  { category: 'other', label: 'Other' },
];

const DEFAULT_CATEGORIES = new Set<ParamCategory>(['knob', 'trigger']);

export function ChromatikTree({
  chromatikEnabled,
  paramsCache,
  onRefresh,
  onBindParam,
  selectedCoord,
  selectedCoordLabel,
  onClearSelection,
}: Props) {
  const [mode, setMode] = useState<Mode>('macros');
  const [filter, setFilter] = useState('');
  const [collapsedNodes, setCollapsedNodes] = useState<Record<string, boolean>>({});
  const [collapsedMacroGroups, setCollapsedMacroGroups] = useState<Record<string, boolean>>({});
  const [collapsedMacroChannels, setCollapsedMacroChannels] = useState<Record<string, boolean>>({});
  const [categories, setCategories] = useState<Set<ParamCategory>>(DEFAULT_CATEGORIES);

  const allParams = useMemo(
    () => (!paramsCache || paramsCache === 'unreachable' ? [] : Array.isArray(paramsCache.params) ? paramsCache.params : []),
    [paramsCache],
  );

  // Building the full tree is a scan over all params (~35k in the real
  // rig), so it's skipped entirely unless the user is actually in 'all'
  // mode — otherwise every macro-mode render (and every keystroke in the
  // search box) would pay for a tree nobody looks at.
  const root = useMemo(() => {
    if (mode !== 'all') return null;
    if (!paramsCache || paramsCache === 'unreachable') return null;
    const filtered = allParams.filter((p) => categories.has(paramCategory(p)));
    return buildParamTree(filtered);
  }, [mode, paramsCache, allParams, categories]);

  // Macro extraction + grouping is a full scan over all params (~35k in the
  // real rig), so it's memoized purely on [allParams] — independent of mode
  // and search, which are cheap to re-derive from the small (~304) result.
  const macroGroups = useMemo(() => buildMacroGroups(allParams), [allParams]);

  // Nest groups under their channel ("Global" first, then channels
  // alphabetically). Cheap — runs over the small (~38) group list, not the
  // full param set, so it's fine to key purely on macroGroups.
  const macroChannels = useMemo(() => buildMacroChannels(macroGroups), [macroGroups]);

  const macroFilteredChannels = useMemo(() => {
    const f = filter.trim().toLowerCase();
    if (!f) return macroChannels;
    const out: MacroChannelNode[] = [];
    for (const c of macroChannels) {
      const groups: MacroGroup[] = [];
      for (const g of c.groups) {
        const params = g.params.filter((p) => paramMatchesFilter(p, f));
        if (params.length) groups.push({ ...g, params });
      }
      if (groups.length) {
        out.push({ name: c.name, groups, paramCount: groups.reduce((n, g) => n + g.params.length, 0) });
      }
    }
    return out;
  }, [macroChannels, filter]);

  function toggleCategory(category: ParamCategory) {
    setCategories((prev) => {
      const next = new Set(prev);
      if (next.has(category)) {
        next.delete(category);
      } else {
        next.add(category);
      }
      return next;
    });
  }

  function isMacroGroupCollapsed(path: string): boolean {
    // Macro groups start expanded — with only ~38 of them there's no need
    // to make the user click twice to see K1..K8.
    return collapsedMacroGroups[path] ?? false;
  }

  function toggleMacroGroupCollapsed(path: string) {
    if (filter.trim()) return; // don't mutate collapse state while filtering
    setCollapsedMacroGroups((prev) => ({ ...prev, [path]: !isMacroGroupCollapsed(path) }));
  }

  function isMacroChannelCollapsed(name: string): boolean {
    // Channels start expanded, same rationale as macro groups above.
    return collapsedMacroChannels[name] ?? false;
  }

  function toggleMacroChannelCollapsed(name: string) {
    if (filter.trim()) return; // don't mutate collapse state while filtering
    setCollapsedMacroChannels((prev) => ({ ...prev, [name]: !isMacroChannelCollapsed(name) }));
  }

  const macroRows: MacroRow[] = useMemo(() => {
    const out: MacroRow[] = [];
    const f = filter.trim();
    for (const c of macroFilteredChannels) {
      const channelExpanded = f ? true : !isMacroChannelCollapsed(c.name);
      out.push({ kind: 'channel', key: 'mchan:' + c.name, channel: c, expanded: channelExpanded });
      if (!channelExpanded) continue;
      for (const g of c.groups) {
        const expanded = f ? true : !isMacroGroupCollapsed(g.componentPath);
        out.push({ kind: 'group', key: 'mgroup:' + g.componentPath, group: g, expanded });
        if (expanded) {
          for (const p of g.params) {
            out.push({ kind: 'param', key: 'mparam:' + p.oscAddress, param: p });
          }
        }
      }
    }
    return out;
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [macroFilteredChannels, filter, collapsedMacroGroups, collapsedMacroChannels]);

  function isNodeCollapsed(path: string, depth: number): boolean {
    if (Object.prototype.hasOwnProperty.call(collapsedNodes, path)) {
      return collapsedNodes[path];
    }
    return depth !== 0; // depth-0 rows (root's direct children) start expanded
  }

  function toggleCollapsed(path: string, depth: number) {
    if (filter.trim()) return; // don't mutate collapse state while filtering
    setCollapsedNodes((prev) => ({ ...prev, [path]: !isNodeCollapsed(path, depth) }));
  }

  // Guarded on mode for the same reason as `root` above: this walks the
  // full tree and re-derives filter matches on every keystroke, which must
  // not happen while the user is in (default) macro mode.
  const [rows, matchedCount]: [Row[], number | null] = useMemo(() => {
    if (mode !== 'all' || !root) return [[], null];
    const f = filter.trim().toLowerCase();
    const matchInfo = f ? computeFilterMatches(root, f) : null;
    const out: Row[] = [];

    // Params attached directly to the root (empty componentPath) render as
    // plain rows with no owning node.
    for (const p of root.params) {
      if (f && !matchInfo!.matchedParams.has(p)) continue;
      out.push({ kind: 'param', key: 'root:' + p.oscAddress, param: p, depth: 0 });
    }

    function walk(node: ParamNode, depth: number) {
      for (const child of node.children.values()) {
        const { names, target } = mergeChain(child);
        if (f && !matchInfo!.visiblePaths.has(target.path)) continue;
        const expanded = f ? true : !isNodeCollapsed(target.path, depth);
        out.push({ kind: 'tree', key: 'tree:' + target.path, names, target, depth, expanded });
        if (expanded) {
          for (const p of target.params) {
            if (f && !matchInfo!.matchedParams.has(p)) continue;
            out.push({ kind: 'param', key: 'param:' + p.oscAddress, param: p, depth: depth + 1 });
          }
          walk(target, depth + 1);
        }
      }
    }
    walk(root, 0);
    return [out, matchInfo ? matchInfo.matchedParams.size : null];
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [mode, root, filter, collapsedNodes]);

  let body: ReactNode;
  if (!chromatikEnabled) {
    body = null;
  } else if (paramsCache === null) {
    body = <div className="empty-msg">loading…</div>;
  } else if (paramsCache === 'unreachable') {
    body = (
      <div className="empty-msg">
        Chromatik not running
        <div style={{ marginTop: 8 }}>
          <button className="btn" onClick={onRefresh}>
            retry
          </button>
        </div>
      </div>
    );
  } else if (mode === 'macros') {
    if (macroGroups.length === 0) {
      body = (
        <div className="macro-empty-msg">
          No macro controls found yet.
          <div style={{ marginTop: 8 }}>
            Macro modulators (MacroKnobs, MacroTriggers, MacroSwitches) expose knob/trigger slots meant for hardware
            binding. This list populates automatically once Chromatik has some running.
          </div>
        </div>
      );
    } else if (macroRows.length === 0) {
      body = <div className="empty-msg">no matching macros</div>;
    } else {
      body = (
        <>
          {macroRows.map((row) =>
            row.kind === 'param' ? (
              <ParamRow key={row.key} param={row.param} depth={2} onBindParam={onBindParam} useDisplayName />
            ) : row.kind === 'group' ? (
              <MacroGroupRow
                key={row.key}
                group={row.group}
                expanded={row.expanded}
                onToggle={() => toggleMacroGroupCollapsed(row.group.componentPath)}
              />
            ) : (
              <MacroChannelRow
                key={row.key}
                channel={row.channel}
                expanded={row.expanded}
                onToggle={() => toggleMacroChannelCollapsed(row.channel.name)}
              />
            ),
          )}
        </>
      );
    }
  } else if (categories.size === 0) {
    body = <div className="empty-msg">no categories selected</div>;
  } else if (rows.length === 0) {
    body = <div className="empty-msg">no matching parameters</div>;
  } else {
    body = (
      <>
        {rows.map((row) =>
          row.kind === 'param' ? (
            <ParamRow key={row.key} param={row.param} depth={row.depth} onBindParam={onBindParam} />
          ) : (
            <TreeRow
              key={row.key}
              names={row.names}
              target={row.target}
              depth={row.depth}
              expanded={row.expanded}
              onToggle={() => toggleCollapsed(row.target.path, row.depth)}
            />
          ),
        )}
      </>
    );
  }

  const total = allParams.length;
  const shown = matchedCount ?? (root ? root.count : 0);
  const macroParamCount = macroFilteredChannels.reduce((n, c) => n + c.paramCount, 0);
  const macroGroupCount = macroFilteredChannels.reduce((n, c) => n + c.groups.length, 0);
  const countText =
    mode === 'macros'
      ? `${macroParamCount} macro${macroParamCount === 1 ? '' : 's'} · ${macroGroupCount} modulator${macroGroupCount === 1 ? '' : 's'} · ${macroFilteredChannels.length} channel${macroFilteredChannels.length === 1 ? '' : 's'}`
      : `${shown} of ${total} shown`;

  return (
    <>
      <div className="panel-head panel-head-stack">
        <div className="binding-status">
          {selectedCoord ? (
            <>
              <span className="binding-status__text">
                Binding → <code>{selectedCoord}</code>
                {selectedCoordLabel ? <> · {selectedCoordLabel}</> : null}
              </span>
              <button type="button" className="clear-btn binding-status__clear" title="clear selection" onClick={onClearSelection}>
                ✕
              </button>
            </>
          ) : (
            <span className="binding-status__text dim">select a Bitwig knob first</span>
          )}
        </div>
        <div className="chip-row" role="group" aria-label="Parameter view">
          <button
            type="button"
            className={'chip' + (mode === 'macros' ? ' active' : '')}
            aria-pressed={mode === 'macros'}
            onClick={() => setMode('macros')}
          >
            Macro controls
          </button>
          <button
            type="button"
            className={'chip' + (mode === 'all' ? ' active' : '')}
            aria-pressed={mode === 'all'}
            onClick={() => setMode('all')}
          >
            All parameters
          </button>
          <span className="chip-count">{countText}</span>
        </div>
        {mode === 'all' ? (
          <div className="chip-row" role="group" aria-label="Parameter categories">
            {CATEGORY_CHIPS.map(({ category, label }) => (
              <button
                key={category}
                type="button"
                className={'chip' + (categories.has(category) ? ' active' : '')}
                aria-pressed={categories.has(category)}
                onClick={() => toggleCategory(category)}
              >
                {label}
              </button>
            ))}
          </div>
        ) : null}
        <div className="panel-head-row">
          <h2>Chromatik Parameters</h2>
          <input
            className="filter"
            placeholder="filter params…"
            value={filter}
            onChange={(e) => setFilter(e.target.value)}
          />
          <button className="btn" onClick={onRefresh}>
            refresh
          </button>
        </div>
      </div>
      <div className="panel-body">{body}</div>
    </>
  );
}

function MacroChannelRow({
  channel,
  expanded,
  onToggle,
}: {
  channel: MacroChannelNode;
  expanded: boolean;
  onToggle: () => void;
}) {
  return (
    <div className="tree-row" style={{ paddingLeft: 14 }} onClick={onToggle}>
      <span className="tree-toggle">{expanded ? '▾' : '▸'}</span>
      <span className="tree-name">{channel.name}</span>
      <span className="tree-count">{channel.paramCount}</span>
    </div>
  );
}

function MacroGroupRow({
  group,
  expanded,
  onToggle,
}: {
  group: MacroGroup;
  expanded: boolean;
  onToggle: () => void;
}) {
  // The channel is already shown by the parent MacroChannelRow — only the
  // intermediate pattern/effect names (if any) plus the modulator's own
  // label need to appear here.
  const subBreadcrumb = group.breadcrumb.slice(1);
  return (
    <div className="tree-row" style={{ paddingLeft: 14 + 16 }} onClick={onToggle} title={group.componentPath}>
      <span className="tree-toggle">{expanded ? '▾' : '▸'}</span>
      <span className="macro-group-heading">
        {subBreadcrumb.length ? (
          <>
            <span className="macro-group-breadcrumb">{subBreadcrumb.join(' › ')}</span>
            <span className="macro-group-sep"> › </span>
          </>
        ) : null}
        <span className="macro-group-label">{group.componentLabel}</span>
      </span>
      <span className="tree-count">{group.params.length}</span>
    </div>
  );
}

function TreeRow({
  names,
  target,
  depth,
  expanded,
  onToggle,
}: {
  names: string[];
  target: ParamNode;
  depth: number;
  expanded: boolean;
  onToggle: () => void;
}) {
  const hasChildren = target.count > 0;
  return (
    <div
      className="tree-row"
      style={{ paddingLeft: 14 + depth * 16, cursor: hasChildren ? undefined : 'default' }}
      onClick={hasChildren ? onToggle : undefined}
    >
      <span className="tree-toggle">{hasChildren ? (expanded ? '▾' : '▸') : ''}</span>
      <span className="tree-name">{names.join('/')}</span>
      {target.label && target.label !== target.name ? (
        <span className="tree-comp-label">— {target.label}</span>
      ) : null}
      <span className="tree-count">{target.count}</span>
    </div>
  );
}

function ParamRow({
  param,
  depth,
  onBindParam,
  useDisplayName,
}: {
  param: ChromatikParam;
  depth: number;
  onBindParam: (oscAddress: string) => void;
  // Macro mode only: prefer the user-renamed macro label ("K1 (CustomName)")
  // set by buildMacroGroups(), when present, over the raw default label.
  useDisplayName?: boolean;
}) {
  const defaultLabel = param.label || param.oscAddress.slice(param.oscAddress.lastIndexOf('/') + 1);
  const shownLabel = (useDisplayName && param.displayName) || defaultLabel;
  const title = useDisplayName && param.displayName ? `${defaultLabel} — ${param.oscAddress}` : undefined;
  return (
    <div
      className="param-row"
      style={{ paddingLeft: 14 + depth * 16 + 12 }}
      onClick={() => onBindParam(param.oscAddress)}
      title={title}
    >
      <span className="label">{shownLabel}</span>
      <span className="addr">{param.oscAddress}</span>
    </div>
  );
}
