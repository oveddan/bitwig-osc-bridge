import type { ChromatikParam } from './api';

export interface ParamNode {
  name: string;
  path: string;
  label: string | null;
  children: Map<string, ParamNode>;
  params: ChromatikParam[];
  count: number;
}

function makeNode(name: string, path: string): ParamNode {
  return { name, path, label: null, children: new Map(), params: [], count: 0 };
}

// Build a tree of nodes from param.componentPath segments, once per fetch.
export function buildParamTree(params: ChromatikParam[]): ParamNode {
  const root = makeNode('', '');
  for (const p of params) {
    const segments = (p.componentPath || '').split('/').filter(Boolean);
    let node = root;
    let curPath = '';
    for (const seg of segments) {
      curPath = curPath ? curPath + '/' + seg : seg;
      let child = node.children.get(seg);
      if (!child) {
        child = makeNode(seg, curPath);
        node.children.set(seg, child);
      }
      node = child;
    }
    node.params.push(p);
    if (p.componentLabel) node.label = p.componentLabel;
  }
  computeCounts(root);
  return root;
}

function computeCounts(node: ParamNode): number {
  let count = node.params.length;
  for (const child of node.children.values()) {
    count += computeCounts(child);
  }
  node.count = count;
  return count;
}

// Follow a chain of nodes that have exactly one child and no params of
// their own, so e.g. "channel" -> "1" renders as a single "channel/1" row.
export function mergeChain(node: ParamNode): { names: string[]; target: ParamNode } {
  const names = [node.name];
  let cur = node;
  while (cur.params.length === 0 && cur.children.size === 1) {
    const next = cur.children.values().next().value as ParamNode;
    names.push(next.name);
    cur = next;
  }
  return { names, target: cur };
}

export function paramMatchesFilter(p: ChromatikParam, filter: string): boolean {
  const hay = [p.label, p.oscAddress, p.componentPath, p.componentLabel]
    .filter(Boolean)
    .join(' ')
    .toLowerCase();
  return hay.includes(filter);
}

export interface FilterMatches {
  matchedParams: Set<ChromatikParam>;
  visiblePaths: Set<string>;
}

// Walk the whole tree once, returning the set of params that directly
// match the filter and the set of node paths that are that match (or an
// ancestor of a match), which is exactly the set of nodes that should
// stay visible / auto-expanded while filtering.
export function computeFilterMatches(root: ParamNode, filter: string): FilterMatches {
  const matchedParams = new Set<ChromatikParam>();
  const visiblePaths = new Set<string>();
  function visit(node: ParamNode): boolean {
    let has = false;
    for (const p of node.params) {
      if (paramMatchesFilter(p, filter)) {
        matchedParams.add(p);
        has = true;
      }
    }
    for (const child of node.children.values()) {
      if (visit(child)) has = true;
    }
    if (has && node.path) visiblePaths.add(node.path);
    return has;
  }
  visit(root);
  return { matchedParams, visiblePaths };
}
