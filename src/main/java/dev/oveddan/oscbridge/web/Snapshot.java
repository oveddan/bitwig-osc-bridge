package dev.oveddan.oscbridge.web;

import java.util.List;

/**
 * Immutable read-model for the web UI. Rebuilt on the control-surface thread
 * (see {@code OscBridgeExtension.buildSnapshot()}) and published via a single
 * volatile field; HTTP handler threads only ever read a reference to one of
 * these, never Bitwig API objects directly.
 */
public final class Snapshot {

  /** One enumerated remote-control knob. {@code coord} is e.g. "t3.k1" or "t3.d1.k2". */
  public record Remote(
    String coord,
    String trackName,
    String deviceName, // null for track-level remotes
    String knobName,
    String boundPath // null if unbound
  ) {
  }

  public record OscTarget(String host, int port, long totalSends) {
  }

  public final List<Remote> remotes;
  public final List<String> slots; // always size 16, "" for empty
  public final OscTarget osc;
  public final boolean chromatikEnabled;
  public final int httpPort;

  public Snapshot(
      List<Remote> remotes,
      List<String> slots,
      OscTarget osc,
      boolean chromatikEnabled,
      int httpPort) {
    this.remotes = remotes;
    this.slots = slots;
    this.osc = osc;
    this.chromatikEnabled = chromatikEnabled;
    this.httpPort = httpPort;
  }
}
