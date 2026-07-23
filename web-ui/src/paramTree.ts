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

export type ParamCategory = 'knob' | 'trigger' | 'enum' | 'other';

const PARAM_TYPE_CATEGORY: Record<string, ParamCategory> = {
  // continuous
  BoundedParameter: 'knob',
  CompoundParameter: 'knob',
  NormalizedParameter: 'knob',
  MutableParameter: 'knob',
  // trigger-like (includes booleans, which act as on/off triggers)
  TriggerParameter: 'trigger',
  QuantizedTriggerParameter: 'trigger',
  BlinkTrigger: 'trigger',
  Launch: 'trigger',
  BooleanParameter: 'trigger',
  // discrete selection (index into a labelled list)
  EnumParameter: 'enum',
  DiscreteParameter: 'enum',
  CompoundDiscreteParameter: 'enum',
  ObjectParameter: 'enum',
  SelectorNormal: 'enum',
  SelectorPriority: 'enum',
  IndexSelector: 'enum',
};

// Unknown/unrecognized param types always fall into 'other' rather than
// being dropped from the tree.
export function paramCategory(param: ChromatikParam): ParamCategory {
  return PARAM_TYPE_CATEGORY[param.type] ?? 'other';
}

export function paramMatchesFilter(p: ChromatikParam, filter: string): boolean {
  const hay = [p.label, p.oscAddress, p.componentPath, p.componentLabel]
    .filter(Boolean)
    .join(' ')
    .toLowerCase();
  return hay.includes(filter);
}

// -- Macro controls --------------------------------------------------------
//
// LX macro modulators (MacroKnobs / MacroTriggers / MacroSwitches) expose 8
// slots each at oscAddress .../macro1 .. .../macro8. `componentType` is only
// present once chromatik-mcp ships it and Chromatik is restarted; until then
// we fall back to matching the address suffix.
//
// IMPORTANT: the address suffix is required in BOTH cases — componentType
// only NARROWS, it never substitutes for the address check. componentType is
// per-COMPONENT ("does this param belong to a macro modulator"), while the
// address suffix is per-PARAMETER ("is this param a macro slot"). Measured
// against a live payload: the 38 macro modulators on the rig own 1,141 params
// total, but only 304 of those are actual macro1..8 slots — the remaining
// 837 are sibling params on the same component (Label, Running, Trigger,
// Reset, MIDI Source, Device Index, MIDI Filter, MIDI Enabled, MIDI Channel,
// Min Note, Note Range, Min Velocity, Velocity Range, Label-1..8). If
// componentType alone gated this, all 837 would flood into the macro list
// once componentType starts arriving. Do not "simplify" this back to an
// either/or check.
const MACRO_COMPONENT_TYPES = new Set(['MacroKnobs', 'MacroTriggers', 'MacroSwitches']);
const MACRO_ADDRESS_RE = /\/macro\d+$/;

export function isMacroParam(param: ChromatikParam): boolean {
  if (!MACRO_ADDRESS_RE.test(param.oscAddress)) return false;
  return param.componentType ? MACRO_COMPONENT_TYPES.has(param.componentType) : true;
}

function macroSlotIndex(param: ChromatikParam): number {
  // Defensive only: by construction every param passed here already matched
  // MACRO_ADDRESS_RE in isMacroParam, so this should never miss. A large
  // sentinel (rather than 0) means an unexpected miss sorts last instead of
  // jumping to the front of the group.
  const m = param.oscAddress.match(/\/macro(\d+)$/);
  return m ? parseInt(m[1], 10) : Number.MAX_SAFE_INTEGER;
}

export interface MacroGroup {
  componentPath: string;
  componentLabel: string;
  breadcrumb: string[];
  params: ChromatikParam[];
}

// Build a componentPath -> componentLabel map from the FULL param list in a
// single pass. Every param carries its own component's label, so this is
// derivable purely from /osc-params — first writer wins (they agree anyway,
// since every param under the same component reports the same label).
export function buildComponentLabelMap(params: ChromatikParam[]): Map<string, string> {
  const map = new Map<string, string>();
  for (const p of params) {
    if (p.componentPath && p.componentLabel && !map.has(p.componentPath)) {
      map.set(p.componentPath, p.componentLabel);
    }
  }
  return map;
}

// Walk a componentPath's ancestor prefixes and emit human names for each
// channel/pattern/effect level, e.g.
//   /lx/mixer/channel/4/pattern/1/pattern/2/modulation/modulator/3
//   -> ["Thunderstorm", "Rack", "Colorization"]
// "/lx", "/mixer", "/modulation" are structural noise and skipped; the
// "modulator/N" suffix is skipped too (and ends the walk) since the
// modulator itself is already shown as the group's main label.
export function breadcrumbFor(componentPath: string, labelMap: Map<string, string>): string[] {
  const segments = (componentPath || '').split('/').filter(Boolean);
  const crumbs: string[] = [];
  let curPath = '';
  let i = 0;
  while (i < segments.length) {
    const seg = segments[i];
    if (seg === 'lx' || seg === 'mixer' || seg === 'modulation') {
      curPath += '/' + seg;
      i++;
      continue;
    }
    if (seg === 'modulator') {
      // the modulator itself is the group's own label — stop here.
      break;
    }
    if (seg === 'channel' || seg === 'pattern' || seg === 'effect') {
      const num = segments[i + 1];
      curPath += '/' + seg + (num !== undefined ? '/' + num : '');
      i += 2;
      const label = labelMap.get(curPath);
      const fallback = seg === 'channel' ? `Channel ${num}` : seg === 'pattern' ? `Pattern ${num}` : `Effect ${num}`;
      crumbs.push(label || fallback);
      continue;
    }
    // Unrecognized segment kind (e.g. "palette") — use a resolvable label
    // for this prefix if the params carry one, otherwise skip defensively
    // rather than crash.
    curPath += '/' + seg;
    const label = labelMap.get(curPath);
    if (label) crumbs.push(label);
    i++;
  }
  // Non-channel roots (e.g. a bare engine-level modulator directly under
  // /lx/modulation/modulator/N) have no ancestor breadcrumb at all — label
  // them explicitly rather than leaving the group heading blank.
  if (crumbs.length === 0) crumbs.push('Global');
  return crumbs;
}

// Sibling StringParameter that carries a macro slot's custom (user-renamed)
// label, e.g. .../macros/label3 next to .../macros/macro3. Only meaningful
// once chromatik-mcp emits StringParameter.value — see ChromatikParam.value.
const MACRO_LABEL_ADDRESS_RE = /\/label(\d+)$/;

// Group macro params by their owning modulator (componentPath), once per
// fetch. Params within a group are sorted macro1..macro8.
export function buildMacroGroups(params: ChromatikParam[]): MacroGroup[] {
  const labelMap = buildComponentLabelMap(params);
  const groups = new Map<string, MacroGroup>();
  // componentPath -> (macro slot index -> custom label), gathered in the
  // same pass over the full param list so this stays a single scan.
  const customLabels = new Map<string, Map<number, string>>();
  for (const p of params) {
    const labelMatch = p.oscAddress.match(MACRO_LABEL_ADDRESS_RE);
    if (labelMatch && typeof p.value === 'string' && p.value.trim()) {
      const key = p.componentPath || '';
      let slots = customLabels.get(key);
      if (!slots) {
        slots = new Map();
        customLabels.set(key, slots);
      }
      slots.set(parseInt(labelMatch[1], 10), p.value);
    }

    if (!isMacroParam(p)) continue;
    const key = p.componentPath || '';
    let group = groups.get(key);
    if (!group) {
      group = {
        componentPath: key,
        componentLabel: p.componentLabel || key || '(unlabeled)',
        breadcrumb: breadcrumbFor(key, labelMap),
        params: [],
      };
      groups.set(key, group);
    }
    group.params.push(p);
  }
  const out = Array.from(groups.values());
  for (const g of out) {
    g.params.sort((a, b) => macroSlotIndex(a) - macroSlotIndex(b));
    // Second pass, but only over this group's ~8 macro params (not the full
    // payload) — attach displayName ("K1 (CustomName)") wherever a sibling
    // labelN param supplied a custom name that differs from the default.
    // Params are shallow-copied rather than mutated in place, since the
    // same param objects are also referenced by the full 'all params' list.
    const slots = customLabels.get(g.componentPath);
    if (slots && slots.size) {
      g.params = g.params.map((p) => {
        const custom = slots.get(macroSlotIndex(p));
        const defaultLabel = p.label || '';
        if (custom && custom !== defaultLabel) {
          return { ...p, displayName: `${defaultLabel} (${custom})` };
        }
        return p;
      });
    }
  }
  out.sort(
    (a, b) =>
      a.breadcrumb.join('/').localeCompare(b.breadcrumb.join('/')) ||
      a.componentLabel.localeCompare(b.componentLabel) ||
      a.componentPath.localeCompare(b.componentPath),
  );
  return out;
}

// Group MacroGroups by the channel (or "Global") they live under — the head
// of each group's breadcrumb — so the tree renders one node per channel with
// its modulator groups nested inside, instead of repeating the channel name
// on every group heading.
export interface MacroChannelNode {
  name: string;
  groups: MacroGroup[];
  paramCount: number;
}

export function buildMacroChannels(groups: MacroGroup[]): MacroChannelNode[] {
  const byChannel = new Map<string, MacroGroup[]>();
  for (const g of groups) {
    const name = g.breadcrumb[0] || 'Global';
    let arr = byChannel.get(name);
    if (!arr) {
      arr = [];
      byChannel.set(name, arr);
    }
    arr.push(g);
  }
  const out: MacroChannelNode[] = [];
  for (const [name, channelGroups] of byChannel) {
    out.push({
      name,
      groups: channelGroups,
      paramCount: channelGroups.reduce((n, g) => n + g.params.length, 0),
    });
  }
  // "Global" always first, then channels alphabetically. Groups within a
  // channel are already in buildMacroGroups' sorted order (breadcrumb was
  // the primary sort key there, so same-channel groups stayed contiguous
  // and relatively ordered).
  out.sort((a, b) => {
    if (a.name === 'Global') return b.name === 'Global' ? 0 : -1;
    if (b.name === 'Global') return 1;
    return a.name.localeCompare(b.name);
  });
  return out;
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
