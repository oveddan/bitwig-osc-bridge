// Types + thin fetch wrapper for the OSC Bridge extension's JSON API,
// served by src/main/java/dev/oveddan/oscbridge/web/WebServer.java.

export interface Remote {
  coord: string;
  trackName: string;
  deviceName: string | null;
  pageIndex: number;
  pageName: string;
  knobName: string;
  boundPath: string | null;
}

export interface OscInfo {
  host: string;
  port: number;
  totalSends: number;
}

export interface ProbeKnob {
  name: string;
  exists: boolean;
  boundPath: string | null;
}

export interface Probe {
  index: number;
  pinned: boolean;
  trackName: string;
  chainName: string;
  deviceName: string;
  deviceExists: boolean;
  pageName: string;
  pageIndex: number;
  pageNames: string[];
  knobs: ProbeKnob[];
}

export interface Snapshot {
  remotes: Remote[];
  slots: (string | null)[];
  osc: OscInfo;
  chromatikEnabled: boolean;
  httpPort: number;
  // Older servers won't send this field — always guard with `?? []`.
  probes?: Probe[];
}

export interface ChromatikParam {
  label: string | null;
  oscAddress: string;
  type: string;
  path?: string;
  componentPath?: string;
  componentLabel?: string;
  componentType?: string;
  units?: string;
  min?: number;
  max?: number;
  normalized?: number;
  // StringParameter value (e.g. macro label1..8). Absent until chromatik-mcp
  // ships it and Chromatik is restarted — always guard, never assume present.
  value?: string;
  // Set only on macro-group params by buildMacroGroups() when a sibling
  // labelN param carries a custom name that differs from the default label
  // ("K1" etc). Never present on params from buildParamTree()/'all' mode.
  displayName?: string;
}

export interface ChromatikParamsResponse {
  count: number;
  params: ChromatikParam[];
}

export class ApiError extends Error {
  status: number;
  body: unknown;
  constructor(message: string, status: number, body: unknown) {
    super(message);
    this.status = status;
    this.body = body;
  }
}

async function api<T>(path: string, opts?: RequestInit): Promise<T> {
  const res = await fetch(path, {
    headers: { 'Content-Type': 'application/json' },
    ...opts,
  });
  let body: unknown = null;
  try {
    body = await res.json();
  } catch {
    // no body
  }
  if (!res.ok) {
    const message =
      (body && typeof body === 'object' && 'message' in body && typeof (body as { message?: unknown }).message === 'string'
        ? (body as { message: string }).message
        : res.statusText) || res.statusText;
    throw new ApiError(message, res.status, body);
  }
  return body as T;
}

export function fetchState(): Promise<Snapshot> {
  return api<Snapshot>('/api/state');
}

export function putSlot(index1based: number, text: string): Promise<Snapshot> {
  return api<Snapshot>(`/api/slots/${index1based}`, {
    method: 'PUT',
    body: JSON.stringify({ text }),
  });
}

export function bindParam(coord: string, oscAddress: string): Promise<{ slot: number }> {
  return api<{ slot: number }>('/api/bind', {
    method: 'POST',
    body: JSON.stringify({ coord, oscAddress }),
  });
}

export function putOscTarget(host: string, port: number): Promise<{ restartRequired: boolean }> {
  return api<{ restartRequired: boolean }>('/api/osc-target', {
    method: 'PUT',
    body: JSON.stringify({ host, port }),
  });
}

export function fetchChromatikParams(): Promise<ChromatikParamsResponse> {
  return api<ChromatikParamsResponse>('/api/chromatik/params');
}

export function captureProbe(index1based: number): Promise<{ ok: true }> {
  return api<{ ok: true }>(`/api/probes/${index1based}/capture`, { method: 'POST' });
}

export function releaseProbe(index1based: number): Promise<{ ok: true }> {
  return api<{ ok: true }>(`/api/probes/${index1based}/release`, { method: 'POST' });
}

export function setProbePage(index1based: number, pageIndex: number): Promise<{ ok: true }> {
  return api<{ ok: true }>(`/api/probes/${index1based}/page`, {
    method: 'PUT',
    body: JSON.stringify({ index: pageIndex }),
  });
}

export function delay(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}
