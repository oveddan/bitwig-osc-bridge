# Bitwig OSC Bridge

A Bitwig Studio controller extension that streams DAW state to an OSC target over UDP.
The transport core is generic OSC; the v1 conventions are shaped for
[Chromatik / LX](https://chromatik.co) so it works with zero mapping configuration:

- **Tempo sync** — Bitwig's BPM is sent as `/lx/tempo/setBPM`, and while the transport
  plays, each beat is sent as `/lx/tempo/beat <absolute 1-indexed beat>`. With
  Chromatik's Tempo clock source set to **OSC**, Chromatik locks to Bitwig's clock.
- **Remote controls → macro knobs** — the selected device's remote-controls page
  (8 knobs) is sent to a global LX Macro Knobs modulator: values to
  `/lx/modulation/Knobs/macro1..8` (normalized 0–1) and knob names to
  `/lx/modulation/Knobs/label1..8`, so Chromatik's macro labels mirror Bitwig.

No MIDI ports, no hardware — it appears in Bitwig as a controller with only a
preferences panel.

## Build

Requires JDK 21+ and Maven (the Bitwig extension API is fetched from
`maven.bitwig.com`).

```sh
mvn package             # produces target/OscBridge.bwextension
mvn package -Pinstall   # also copies it to ~/Documents/Bitwig Studio/Extensions/ (macOS)
```

## Setup

**Bitwig**: Settings → Controllers → Add Controller → vendor **lx-mcp**, model
**OSC Bridge** (no auto-detect — add it manually). Preferences let you set the OSC
target host/port (default `127.0.0.1:3030`, Chromatik's default OSC receive port),
the macro base path, and toggles for the tempo and remote-control streams.

**Chromatik**:

1. Enable OSC input (RX) on port 3030.
2. To slave the clock: set Tempo → clock source to **OSC**.
3. For the knobs: add a global **Macro Knobs** modulator, keep its default label
   **Knobs** (or change the extension's "Macro base path" preference to match its
   canonical path). Map the macros onto whatever should move.

## Design notes / roadmap

The mapping intelligence deliberately lives elsewhere: this extension streams a
stable, convention-shaped address space, and richer routing is done on the LX side
(modulation mapping, or an AI session driving [lx-mcp](https://github.com/oveddan/lx-mcp)).
Planned next steps:

- Embedded MCP server (same pattern as lx-mcp, with `~/.bitwig-mcp/status.json`
  discovery) so an AI session can enumerate Bitwig state and edit a mapping table.
- Arbitrary mapping table (source → OSC address template), persisted per-project
  via `DocumentState`, hand-editable offline.
- Local web UI served by the same embedded server for no-AI mapping edits.
- Generic profiles beyond Chromatik (the OSC core has no LX dependency; only the
  default address conventions do).
