import { useMemo, useState, type ReactNode } from 'react';
import type { ChromatikParam, ChromatikParamsResponse } from '../api';
import { buildParamTree, computeFilterMatches, mergeChain, type ParamNode } from '../paramTree';

interface Props {
  chromatikEnabled: boolean;
  paramsCache: ChromatikParamsResponse | 'unreachable' | null;
  onRefresh: () => void;
  onBindParam: (oscAddress: string) => void;
}

type Row =
  | { kind: 'param'; key: string; param: ChromatikParam; depth: number }
  | { kind: 'tree'; key: string; names: string[]; target: ParamNode; depth: number; expanded: boolean };

export function ChromatikTree({ chromatikEnabled, paramsCache, onRefresh, onBindParam }: Props) {
  const [filter, setFilter] = useState('');
  const [collapsedNodes, setCollapsedNodes] = useState<Record<string, boolean>>({});

  const root = useMemo(() => {
    if (!paramsCache || paramsCache === 'unreachable') return null;
    return buildParamTree(Array.isArray(paramsCache.params) ? paramsCache.params : []);
  }, [paramsCache]);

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

  const rows: Row[] = useMemo(() => {
    if (!root) return [];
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
    return out;
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [root, filter, collapsedNodes]);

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

  return (
    <>
      <div className="panel-head">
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
      <div className="panel-body">{body}</div>
    </>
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
}: {
  param: ChromatikParam;
  depth: number;
  onBindParam: (oscAddress: string) => void;
}) {
  return (
    <div
      className="param-row"
      style={{ paddingLeft: 14 + depth * 16 + 12 }}
      onClick={() => onBindParam(param.oscAddress)}
    >
      <span className="label">{param.label}</span>
      <span className="addr">{param.oscAddress}</span>
    </div>
  );
}
