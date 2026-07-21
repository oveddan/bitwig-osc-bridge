package dev.oveddan.oscbridge.web;

import java.util.List;

/**
 * Immutable read-model for the web UI. Rebuilt on the control-surface thread
 * (see {@code OscBridgeExtension.buildSnapshot()}) and published via a single
 * volatile field; HTTP handler threads only ever read a reference to one of
 * these, never Bitwig API objects directly.
 */
public final class Snapshot {

  /**
   * One enumerated remote-control knob on one remote-controls page.
   * {@code coord} is e.g. "t3.k1" or "t3.d1.k2" for page 1 (omitted for
   * canonicality), or "t3.p2.k1" / "t3.d1.p2.k1" for page >= 2.
   */
  public record Remote(
    String coord,
    String trackName,
    String deviceName, // null for track-level remotes
    int pageIndex, // 1-based
    String pageName,
    String knobName,
    String boundPath // null if unbound
  ) {
  }

  public record OscTarget(String host, int port, long totalSends) {
  }

  /** One remote-control knob on a probe's currently-followed/pinned device. */
  public record ProbeKnob(String name, boolean exists, String boundPath /* null if unbound */) {
  }

  /**
   * A follow-selection probe: a {@code CursorTrack} + {@code PinnableCursorDevice}
   * pair that can be pinned to any device (however deeply nested) the user
   * selects in Bitwig. {@code index} is 1-based. When {@code !pinned}, the
   * fields reflect the live selection preview rather than a captured device.
   */
  public record Probe(
    int index,
    boolean pinned,
    String trackName,
    String chainName,
    String deviceName,
    boolean deviceExists,
    String pageName,
    int pageIndex,
    List<String> pageNames,
    List<ProbeKnob> knobs
  ) {
  }

  public final List<Remote> remotes;
  public final List<String> slots; // always size 16, "" for empty
  public final OscTarget osc;
  public final boolean chromatikEnabled;
  public final int httpPort;
  public final List<Probe> probes;

  public Snapshot(
      List<Remote> remotes,
      List<String> slots,
      OscTarget osc,
      boolean chromatikEnabled,
      int httpPort,
      List<Probe> probes) {
    this.remotes = remotes;
    this.slots = slots;
    this.osc = osc;
    this.chromatikEnabled = chromatikEnabled;
    this.httpPort = httpPort;
    this.probes = probes;
  }
}
