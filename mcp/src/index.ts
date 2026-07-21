#!/usr/bin/env node
import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { StdioServerTransport } from "@modelcontextprotocol/sdk/server/stdio.js";
import { z } from "zod";
import { bridgeRequest } from "./bridge.js";

const server = new McpServer({
  name: "bitwig-osc-bridge",
  version: "0.1.0",
});

/** JSON-stringifies a tool result as the single text content block MCP expects. */
function jsonResult(value: unknown) {
  return {
    content: [{ type: "text" as const, text: JSON.stringify(value, null, 2) }],
  };
}

server.registerTool(
  "get_state",
  {
    title: "Get bridge state",
    description:
      "The discovery entry point for this bridge — call this first. Returns the full " +
      "current state: `remotes[]` are every existing Bitwig remote-control knob, each " +
      "addressed by a coordinate (`t3.k1` = track 3's own remote page, knob 1; " +
      "`t3.d1.k2` = track 3 device 1's remote page, knob 2; `t3.d1.p2.k1` = page 2 of " +
      "that device's remotes, knob 1 — page 1 may omit `.p1`). `probes[]` are 8 " +
      "capturable cursors that can reach devices nested arbitrarily deep (e.g. inside " +
      "Grid chains) that the static track/device banks above cannot address; their " +
      "knobs are addressed as `p1.k1` .. `p8.k8`, using whichever remote page each " +
      "probe currently has selected. `slots[]` is the list of the 16 raw mapping " +
      "lines (each `\"<coord> <oscPath>\"` or empty) that actually drive OSC output — " +
      "a remote only streams if some slot's coord matches it.",
    inputSchema: {},
  },
  async () => jsonResult(await bridgeRequest("GET", "/api/state"))
);

server.registerTool(
  "set_slot",
  {
    title: "Set one mapping slot",
    description:
      "Writes one of the 16 mapping slots (1-16). `text` must be empty (clears the " +
      "slot) or match `<coord> <oscPath>`, e.g. `t3.d1.k2 /lx/modulation/Globals/macro2` " +
      "— coord syntax is `t<track>[.d<device>][.p<page>].k<knob>` for a track/device " +
      "remote, or `p<probe>.k<knob>` for a probe. Returns the full updated state.",
    inputSchema: {
      slot: z.number().int().min(1).max(16).describe("1-based slot number, 1-16"),
      text: z.string().describe("'<coord> <oscPath>', or '' to clear the slot"),
    },
  },
  async ({ slot, text }) =>
    jsonResult(await bridgeRequest("PUT", `/api/slots/${slot}`, { text }))
);

server.registerTool(
  "set_all_slots",
  {
    title: "Replace all 16 mapping slots",
    description:
      "Replaces all 16 mapping slots at once. `slots` must have exactly 16 entries, " +
      "each empty or a valid '<coord> <oscPath>' line (same syntax as set_slot). " +
      "Returns the full updated state.",
    inputSchema: {
      slots: z
        .array(z.string())
        .length(16)
        .describe("Exactly 16 entries, each '' or '<coord> <oscPath>'"),
    },
  },
  async ({ slots }) => jsonResult(await bridgeRequest("PUT", "/api/slots", { slots }))
);

server.registerTool(
  "bind",
  {
    title: "Bind a remote to an OSC address",
    description:
      "Binds a remote-control coord to an OSC address. If a slot is already bound to " +
      "that exact coord, its OSC address is replaced in place; otherwise the first " +
      "empty slot is used. Fails with a 'slots_full' error if all 16 slots are " +
      "occupied by other coords. Returns { slot } — the 1-based slot number used.",
    inputSchema: {
      coord: z
        .string()
        .describe("Remote-control coord, e.g. 't3.k1', 't3.d1.k2', 't3.d1.p2.k1', or 'p1.k3'"),
      oscAddress: z.string().describe("Full OSC address, e.g. '/lx/modulation/Globals/macro2'"),
    },
  },
  async ({ coord, oscAddress }) =>
    jsonResult(await bridgeRequest("POST", "/api/bind", { coord, oscAddress }))
);

server.registerTool(
  "capture_probe",
  {
    title: "Capture a probe onto the current Bitwig selection",
    description:
      "Pins probe `probe` (1-8) to whatever track/device is currently selected in " +
      "Bitwig. The target device must already be selected in Bitwig before calling " +
      "this — capture does not change the Bitwig selection itself, it only pins the " +
      "probe cursor to follow it no further. Use this to reach deeply nested devices " +
      "(e.g. inside a Grid FX chain) that the fixed track/device banks can't address.",
    inputSchema: {
      probe: z.number().int().min(1).max(8).describe("1-based probe number, 1-8"),
    },
  },
  async ({ probe }) => jsonResult(await bridgeRequest("POST", `/api/probes/${probe}/capture`))
);

server.registerTool(
  "release_probe",
  {
    title: "Release a captured probe",
    description:
      "Unpins probe `probe` (1-8) so it resumes following Bitwig's selection instead " +
      "of staying locked to a captured device.",
    inputSchema: {
      probe: z.number().int().min(1).max(8).describe("1-based probe number, 1-8"),
    },
  },
  async ({ probe }) => jsonResult(await bridgeRequest("POST", `/api/probes/${probe}/release`))
);

server.registerTool(
  "set_probe_page",
  {
    title: "Select a probe's remote-controls page",
    description:
      "Changes which remote-controls page probe `probe` (1-8) currently exposes as " +
      "p<probe>.k1..k8. `pageIndex` is 0-based (0 = first page).",
    inputSchema: {
      probe: z.number().int().min(1).max(8).describe("1-based probe number, 1-8"),
      pageIndex: z.number().int().min(0).describe("0-based remote-controls page index"),
    },
  },
  async ({ probe, pageIndex }) =>
    jsonResult(await bridgeRequest("PUT", `/api/probes/${probe}/page`, { index: pageIndex }))
);

server.registerTool(
  "set_osc_target",
  {
    title: "Set the OSC send target",
    description:
      "Changes the host/port the bridge sends OSC messages to (persisted as the " +
      "controller's Host/Port preferences). The response includes " +
      "`restartRequired: true` — after calling this, tell the user the OSC Bridge " +
      "controller must be re-enabled in Bitwig (Settings > Controllers) for the new " +
      "target to take effect; the change does not apply live.",
    inputSchema: {
      host: z.string().describe("Target host, e.g. '127.0.0.1'"),
      port: z.number().int().min(1).max(65535).describe("Target UDP port, 1-65535"),
    },
  },
  async ({ host, port }) =>
    jsonResult(await bridgeRequest("PUT", "/api/osc-target", { host, port }))
);

server.registerTool(
  "list_chromatik_params",
  {
    title: "List Chromatik's OSC-addressable parameters",
    description:
      "Fetches the list of OSC-addressable parameters currently exposed by a running " +
      "Chromatik/LX instance, for choosing oscAddress values to bind to. Requires the " +
      "Chromatik integration to be enabled in the OSC Bridge controller's preferences " +
      "and Chromatik itself to be running and reachable.",
    inputSchema: {},
  },
  async () => {
    try {
      return jsonResult(await bridgeRequest("GET", "/api/chromatik/params"));
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      if (message.includes("(disabled)")) {
        throw new Error("Chromatik integration disabled in extension preferences");
      }
      if (message.includes("(chromatik_not_running)")) {
        throw new Error("Chromatik is not running");
      }
      throw err;
    }
  }
);

const transport = new StdioServerTransport();
await server.connect(transport);
