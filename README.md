# Bitwig OSC Bridge

A Bitwig Studio controller extension that streams DAW state to an OSC target over UDP.
The transport core is generic OSC; the v1 conventions are shaped for
[Chromatik / LX](https://chromatik.co) so it works with zero mapping configuration:

- **Tempo sync** — Bitwig's BPM is sent as `/lx/tempo/setBPM`, and while the transport
  plays, each beat is sent as `/lx/tempo/beat <absolute 1-indexed beat>`. With
  Chromatik's Tempo clock source set to **OSC**, Chromatik locks to Bitwig's clock.
- **Remote controls → any parameter** — the selected device's remote-controls page
  (8 knobs) routes knob-by-knob to full OSC parameter paths you set per-project in
  Bitwig's **Studio I/O panel** ("OSC Knob Targets", saved in the Bitwig project).
  There is no fixed base path: a knob can drive a macro on any modulator at any
  level (`/lx/modulation/Globals/macro1`, a knob inside a channel or pattern), a
  channel fader (`/lx/mixer/channel/5/fader`), or any other OSC-addressable
  parameter. Values are sent as normalized 0–1 floats. When a target is a macro
  (`…/macroN`), the Bitwig knob's name is also mirrored onto the modulator's
  matching `…/labelN`.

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
**OSC Bridge** (no auto-detect — add it manually). Preferences hold the OSC
target host/port (default `127.0.0.1:3030`, Chromatik's default OSC receive port)
and toggles for the tempo and remote-control streams. Knob routing lives in the
**Studio I/O panel** (per-project): paste each knob's target OSC path there.

**Chromatik**:

1. Enable OSC input (RX) on port 3030.
2. To slave the clock: set Tempo → clock source to **OSC**.
3. Find a target's OSC path (e.g. a Macro Knobs modulator's `…/macro1`) and paste
   it into the matching "Knob N" field in Bitwig's Studio I/O panel. Modulator
   addresses use their label, e.g. a MacroKnobs modulator named "Globals" is
   `/lx/modulation/Globals/macro1..8`.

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
