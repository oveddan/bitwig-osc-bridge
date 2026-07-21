// Types + thin fetch wrapper for the OSC Bridge extension's JSON API,
// served by src/main/java/dev/oveddan/oscbridge/web/WebServer.java.

export interface Remote {
  coord: string;
  trackName: string;
  deviceName: string | null;
  knobName: string;
  boundPath: string | null;
}

export interface OscInfo {
  host: string;
  port: number;
  totalSends: number;
}

export interface Snapshot {
  remotes: Remote[];
  slots: (string | null)[];
  osc: OscInfo;
  chromatikEnabled: boolean;
  httpPort: number;
}

export interface ChromatikParam {
  label: string;
  oscAddress: string;
  componentPath?: string;
  componentLabel?: string;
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

export function delay(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}
