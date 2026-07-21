import { readFile } from "node:fs/promises";
import { homedir } from "node:os";
import { join } from "node:path";

const STATUS_FILE = join(homedir(), ".bitwig-osc-bridge", "status.json");
const REQUEST_TIMEOUT_MS = 5000;
const NOT_RUNNING_MESSAGE =
  "Bitwig OSC Bridge is not running (is Bitwig open with the OSC Bridge controller enabled?)";

interface StatusFile {
  pid: number;
  port: number;
  url: string;
  startedAt: number;
}

interface ErrorBody {
  error?: string;
  message?: string;
}

export class BridgeError extends Error {}

/** Reads ~/.bitwig-osc-bridge/status.json fresh on every call — the port can
 * change any time the controller is re-enabled (e.g. after a bind port
 * conflict), so nothing here may be cached across requests. */
async function readStatus(): Promise<StatusFile> {
  let raw: string;
  try {
    raw = await readFile(STATUS_FILE, "utf8");
  } catch {
    throw new BridgeError(NOT_RUNNING_MESSAGE);
  }
  try {
    const parsed = JSON.parse(raw) as StatusFile;
    if (typeof parsed.port !== "number") {
      throw new Error("missing port");
    }
    return parsed;
  } catch {
    throw new BridgeError(NOT_RUNNING_MESSAGE);
  }
}

/**
 * Issues a JSON request against the running bridge's embedded HTTP server.
 * The host is always 127.0.0.1 (the server only ever binds there); the port
 * is re-discovered from status.json on every call.
 */
export async function bridgeRequest<T = unknown>(
  method: string,
  path: string,
  body?: unknown
): Promise<T> {
  const status = await readStatus();
  const url = `http://127.0.0.1:${status.port}${path}`;

  let response: Response;
  try {
    response = await fetch(url, {
      method,
      headers: body === undefined ? undefined : { "Content-Type": "application/json" },
      body: body === undefined ? undefined : JSON.stringify(body),
      signal: AbortSignal.timeout(REQUEST_TIMEOUT_MS),
    });
  } catch (err) {
    if (err instanceof Error && (err.name === "TimeoutError" || err.name === "AbortError")) {
      throw new BridgeError("Bitwig OSC Bridge did not respond within 5s (it may be busy or hung)");
    }
    throw new BridgeError(NOT_RUNNING_MESSAGE);
  }

  const text = await response.text();
  let json: unknown = undefined;
  if (text.length > 0) {
    try {
      json = JSON.parse(text);
    } catch {
      // Non-JSON body (shouldn't happen for /api/*); fall through and let
      // the status check below decide whether to surface it as an error.
    }
  }

  if (!response.ok) {
    const errBody = (json ?? {}) as ErrorBody;
    const code = errBody.error ?? String(response.status);
    const message = errBody.message ?? (text || response.statusText);
    throw new BridgeError(`Bitwig OSC Bridge request failed (${code}): ${message}`);
  }

  return json as T;
}
