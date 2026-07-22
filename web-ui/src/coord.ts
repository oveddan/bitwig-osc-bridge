// Shared helpers for working with "coord" strings (p1.k1, t1.k1, t1.d1.p2.k1,
// …) against a Snapshot. Used by ProbesPanel/RemotesPanel (slot lookup for
// clear buttons) and by App/ChromatikTree/SlotsPanel (human-readable
// resolution of the currently-armed coord and of already-bound slots).

import type { Snapshot } from './api';

// Find which mapping slot (0-based) currently targets `coord`, or -1.
export function slotIndexForCoord(snapshot: Snapshot, coord: string): number {
  for (let i = 0; i < snapshot.slots.length; i++) {
    const text = snapshot.slots[i] || '';
    const firstToken = text.trim().split(/\s+/)[0];
    if (firstToken === coord) return i;
  }
  return -1;
}

export interface ResolvedCoord {
  // Human-readable description of the thing the coord points at, e.g.
  // "Hyperspace / Cutoff" or the bare coord (when found is false).
  label: string;
  found: boolean;
}

const PROBE_COORD_RE = /^p(\d+)\.k(\d+)$/;
const T_COORD_RE = /^t(\d+)(?:\.d(\d+))?(?:\.p(\d+))?\.k(\d+)$/;

// Mirror the server's canonicalCoord: the ".pN" page segment is omitted
// when the page is 1 (or absent), so a hand-typed `t3.p1.k1` matches the
// canonical `t3.k1` the server stores. Probe coords have no page segment
// and are left untouched (handled separately by PROBE_COORD_RE).
function canonicalCoord(coord: string): string {
  const m = coord.match(T_COORD_RE);
  if (!m) return coord;
  const [, t, d, page, k] = m;
  const pageSuffix = page === undefined || page === '1' ? '' : `.p${page}`;
  return d === undefined ? `t${t}${pageSuffix}.k${k}` : `t${t}.d${d}${pageSuffix}.k${k}`;
}

// Resolve a coord string to a human-readable label using whatever the
// snapshot currently knows about probes/remotes. Handles both coord
// families: pN.kK (probes) and tN[.dM][.pP].kK (track/device remotes,
// which the server already gives us as a fully-formed `coord` string on
// each Remote — no need to re-derive the segments here).
export function resolveCoord(snapshot: Snapshot | null, coord: string): ResolvedCoord {
  if (!snapshot) return { label: coord, found: false };

  const probeMatch = coord.match(PROBE_COORD_RE);
  if (probeMatch) {
    const probeIndex = parseInt(probeMatch[1], 10);
    const knobIndex = parseInt(probeMatch[2], 10);
    const probe = (snapshot.probes ?? []).find((p) => p.index === probeIndex);
    if (probe) {
      const knob = probe.knobs[knobIndex - 1];
      const knobName = knob?.name || `knob ${knobIndex}`;
      const device = probe.deviceName || `probe ${probeIndex}`;
      return { label: `${device} / ${knobName}`, found: true };
    }
    return { label: coord, found: false };
  }

  const canonical = canonicalCoord(coord);
  const remote = snapshot.remotes.find((r) => r.coord === canonical);
  if (remote) {
    const parts = [remote.trackName, remote.deviceName, remote.knobName].filter(Boolean);
    return { label: parts.join(' / '), found: true };
  }

  return { label: coord, found: false };
}
