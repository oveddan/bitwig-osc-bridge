package dev.oveddan.oscbridge;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.bitwig.extension.api.opensoundcontrol.OscConnection;
import com.bitwig.extension.api.opensoundcontrol.OscModule;
import com.bitwig.extension.controller.ControllerExtension;
import com.bitwig.extension.controller.api.ControllerHost;
import com.bitwig.extension.controller.api.CursorRemoteControlsPage;
import com.bitwig.extension.controller.api.Device;
import com.bitwig.extension.controller.api.DeviceBank;
import com.bitwig.extension.controller.api.DocumentState;
import com.bitwig.extension.controller.api.Preferences;
import com.bitwig.extension.controller.api.RemoteControl;
import com.bitwig.extension.controller.api.SettableBooleanValue;
import com.bitwig.extension.controller.api.SettableRangedValue;
import com.bitwig.extension.controller.api.SettableStringValue;
import com.bitwig.extension.controller.api.Track;
import com.bitwig.extension.controller.api.TrackBank;

import dev.oveddan.oscbridge.web.ChromatikClient;
import dev.oveddan.oscbridge.web.Snapshot;
import dev.oveddan.oscbridge.web.StatusFile;
import dev.oveddan.oscbridge.web.WebServer;

/**
 * Streams Bitwig remote-control values to OSC (by default Chromatik/LX on
 * localhost:3030).
 *
 * The project's remotes are enumerated through a fixed-size bank tree
 * (tracks x devices x 8 remote knobs). Any remote — including Grid values
 * added to a device's remote page — can be bound to a full OSC address via
 * per-project mapping slots in the Studio I/O panel. Bound knobs stream their
 * modulated value (modulation included, host control-rate push), so grid
 * LFOs/followers reach Chromatik, not just the knob's set position.
 *
 * Slot syntax: t<track>.d<device>.k<knob> <osc path>   (1-based indices)
 * e.g.  t3.d1.k2 /lx/modulation/Globals/macro2
 * Use the "Print remotes" button (controller preferences) to dump the
 * coordinate inventory to the controller console.
 */
public class OscBridgeExtension extends ControllerExtension {

  private static final int NUM_TRACKS = 32;
  private static final int NUM_DEVICES = 8;
  private static final int NUM_KNOBS = 8;
  private static final int NUM_SLOTS = 16;

  // t3.k1 = track-level remote; t3.d2.k1 = device-level remote
  private static final Pattern SLOT =
    Pattern.compile("^t(\\d+)(?:\\.d(\\d+))?\\.k(\\d+)\\s+(/\\S+)$");

  private static final int DEFAULT_HTTP_PORT = 3131;

  private ControllerHost host;
  private OscModule oscModule;
  private OscConnection osc;

  private String targetHost = "127.0.0.1";
  private int targetPort = 3030;
  private SettableStringValue hostSetting;
  private SettableRangedValue portSetting;

  private volatile boolean chromatikEnabled = true;
  private volatile long totalSends = 0;
  private volatile Snapshot snapshot;

  private final ConcurrentLinkedQueue<Runnable> mutationQueue = new ConcurrentLinkedQueue<>();
  private final ChromatikClient chromatikClient = new ChromatikClient();
  private WebServer webServer;
  private long tickCount = 0;

  private TrackBank trackBank;
  private final RemoteControl[][][] knobs =
    new RemoteControl[NUM_TRACKS][NUM_DEVICES][NUM_KNOBS];
  private final String[][][] bindings = new String[NUM_TRACKS][NUM_DEVICES][NUM_KNOBS];
  private final double[][][] lastValues = new double[NUM_TRACKS][NUM_DEVICES][NUM_KNOBS];
  private final String[] slotTexts = new String[NUM_SLOTS];
  private final SettableStringValue[] slotSettings = new SettableStringValue[NUM_SLOTS];
  private final String[][] deviceNames = new String[NUM_TRACKS][NUM_DEVICES];

  private java.nio.file.Path mappingsPath;
  private long mappingsLastModified;

  // track-level remote pages (t3.k1), separate from per-device pages
  private final RemoteControl[][] trackKnobs = new RemoteControl[NUM_TRACKS][NUM_KNOBS];
  private final String[][] trackBindings = new String[NUM_TRACKS][NUM_KNOBS];
  private final double[][] trackLastValues = new double[NUM_TRACKS][NUM_KNOBS];
  private final long[][] trackCounts = new long[NUM_TRACKS][NUM_KNOBS];

  // update-rate measurement, dumped by the "Print OSC stats" button
  private final long[][][] updateCounts = new long[NUM_TRACKS][NUM_DEVICES][NUM_KNOBS];
  private long statsSinceMs = 0;

  protected OscBridgeExtension(OscBridgeExtensionDefinition definition, ControllerHost host) {
    super(definition, host);
  }

  @Override
  public void init() {
    this.host = getHost();
    this.oscModule = host.getOscModule();
    this.statsSinceMs = System.currentTimeMillis();

    // oscModule.connectToUdpServer() may only be called synchronously during
    // init() — not from a settings observer, even one fired for the initial
    // value, since those callbacks are dispatched after init() returns. So we
    // read the saved/default host+port directly and connect once, here.
    final Preferences prefs = host.getPreferences();
    this.hostSetting = prefs.getStringSetting("Host", "OSC Target", 40, targetHost);
    this.portSetting = prefs.getNumberSetting("Port", "OSC Target", 1, 65535, 1, "", targetPort);
    this.targetHost = this.hostSetting.get().trim();
    this.targetPort = (int) this.portSetting.getRaw();

    this.hostSetting.addValueObserver(value -> {
      this.targetHost = value.trim();
      notifyRestartNeeded();
    });
    this.portSetting.addRawValueObserver(value -> {
      this.targetPort = (int) value;
      notifyRestartNeeded();
    });
    prefs.getSignalSetting("Inventory", "Remotes", "Print remotes")
      .addSignalObserver(this::printInventory);
    prefs.getSignalSetting("Stats", "Remotes", "Print OSC stats")
      .addSignalObserver(this::printStats);

    // Web UI preferences. HTTP port is read synchronously here (same reasoning
    // as the OSC target above: the web server must be started once, from
    // init(), before any observer callbacks are dispatched).
    final SettableRangedValue httpPortSetting =
      prefs.getNumberSetting("HTTP Port", "Web UI", 1, 65535, 1, "", DEFAULT_HTTP_PORT);
    final int httpPortPref = (int) httpPortSetting.getRaw();
    final SettableBooleanValue chromatikEnabledSetting =
      prefs.getBooleanSetting("Enable Chromatik integration", "Web UI", true);
    this.chromatikEnabled = chromatikEnabledSetting.get();
    chromatikEnabledSetting.addValueObserver(value -> this.chromatikEnabled = value);

    this.trackBank = host.createTrackBank(NUM_TRACKS, 0, 0);
    for (int t = 0; t < NUM_TRACKS; t++) {
      final Track track = this.trackBank.getItemAt(t);
      track.exists().markInterested();
      track.name().markInterested();
      final CursorRemoteControlsPage trackPage =
        track.createCursorRemoteControlsPage(NUM_KNOBS);
      for (int k = 0; k < NUM_KNOBS; k++) {
        final int ti = t, ki = k;
        final RemoteControl knob = trackPage.getParameter(k);
        this.trackKnobs[t][k] = knob;
        knob.exists().markInterested();
        knob.name().markInterested();
        knob.modulatedValue().addValueObserver(value -> {
          this.trackLastValues[ti][ki] = value;
          final String path = this.trackBindings[ti][ki];
          if (path != null) {
            this.trackCounts[ti][ki]++;
            send(path, (float) value);
          }
        });
      }
      final DeviceBank deviceBank = track.createDeviceBank(NUM_DEVICES);
      for (int d = 0; d < NUM_DEVICES; d++) {
        final int tn = t, dn = d;
        final Device device = deviceBank.getDevice(d);
        device.exists().markInterested();
        device.name().addValueObserver(name -> this.deviceNames[tn][dn] = name);
        final CursorRemoteControlsPage page =
          device.createCursorRemoteControlsPage(NUM_KNOBS);
        for (int k = 0; k < NUM_KNOBS; k++) {
          final int ti = t, di = d, ki = k;
          final RemoteControl knob = page.getParameter(k);
          this.knobs[t][d][k] = knob;
          knob.exists().markInterested();
          knob.name().markInterested();
          knob.modulatedValue().addValueObserver(value -> {
            this.lastValues[ti][di][ki] = value;
            final String path = this.bindings[ti][di][ki];
            if (path != null) {
              this.updateCounts[ti][di][ki]++;
              send(path, (float) value);
            }
          });
        }
      }
    }

    // Per-project mapping slots, edited in the Studio I/O panel
    final DocumentState documentState = host.getDocumentState();
    for (int s = 0; s < NUM_SLOTS; s++) {
      final int slot = s;
      final SettableStringValue setting =
        documentState.getStringSetting("Map " + (s + 1), "OSC Mappings", 80, "");
      this.slotSettings[slot] = setting;
      setting.addValueObserver(value -> {
        this.slotTexts[slot] = value;
        rebuildBindings();
      });
    }

    connect();
    host.showPopupNotification("OSC Bridge → " + this.targetHost + ":" + this.targetPort);

    // Watch ~/.bitwig-osc-bridge/mappings.txt so external tooling can create
    // bindings without the Studio I/O panel. Record the current state without
    // applying it — a pre-existing file must not clobber the per-project slots
    // just loaded from the Bitwig project — then poll for changes as part of
    // the tick() loop below.
    this.mappingsPath = java.nio.file.Paths.get(
      System.getProperty("user.home"), ".bitwig-osc-bridge", "mappings.txt");
    this.mappingsLastModified = mappingsFileLastModified();

    buildSnapshot();
    startWebServer(httpPortPref);
    // startWebServer() sets this.webServer, which buildSnapshot() reads for
    // httpPort — rebuild once more so the first published snapshot doesn't
    // report httpPort=-1 for the ~250ms until the next tick().
    buildSnapshot();

    host.scheduleTask(this::tick, 250);
  }

  private void startWebServer(int preferredPort) {
    try {
      this.webServer = new WebServer(
        preferredPort,
        () -> this.snapshot,
        this::submitMutation,
        this::setSlotText,
        this::setAllSlotTexts,
        this::bindSlot,
        this::setOscTargetPref,
        SLOT,
        NUM_SLOTS,
        this.chromatikClient);
      final int boundPort = this.webServer.getPort();
      final String url = "http://127.0.0.1:" + boundPort + "/";
      host.showPopupNotification("OSC Bridge web UI → " + url);
      StatusFile.write(
        ProcessHandle.current().pid(), boundPort, url, System.currentTimeMillis());
    } catch (Exception e) {
      host.errorln("OSC Bridge: could not start web server: " + e.getMessage());
    }
  }

  @Override
  public void flush() {
  }

  @Override
  public void exit() {
    if (this.webServer != null) {
      this.webServer.stop();
      this.webServer = null;
    }
    StatusFile.delete();
    this.osc = null;
    host.showPopupNotification("OSC Bridge stopped");
  }

  /**
   * Recurring poll (rescheduled every 250ms) — must never die or stop
   * rescheduling. Drains queued web-UI mutations (control-surface-thread-only
   * API calls), checks mappings.txt at its original ~1s cadence, then rebuilds
   * the volatile snapshot the web server reads from.
   */
  private void tick() {
    try {
      drainMutationQueue();
      this.tickCount++;
      if (this.tickCount % 4 == 0) {
        watchMappingsFile();
      }
      buildSnapshot();
    } catch (Exception e) {
      host.errorln("OSC Bridge: tick failed: " + e.getMessage());
    } finally {
      host.scheduleTask(this::tick, 250);
    }
  }

  private void drainMutationQueue() {
    Runnable job;
    while ((job = this.mutationQueue.poll()) != null) {
      job.run();
    }
  }

  /**
   * Runs {@code job} on the control-surface thread (via the mutation queue
   * drained in {@link #tick()}) and blocks the calling (HTTP handler) thread
   * for up to a few seconds for the result. Mirrors the pattern already
   * proven by {@link #applyMappingsFile()}, which calls
   * {@code SettableStringValue.set()} from a {@code scheduleTask} callback.
   *
   * <p>Note on timeout semantics: if the wait times out, the job has already
   * been enqueued and is <em>not</em> cancelled — it still sits in
   * {@link #mutationQueue} and will run on the control-surface thread as soon
   * as it resumes draining the queue (e.g. once the controller is re-enabled).
   * This method is at-least-once, not at-most-once: a caller that receives a
   * {@link WebServer.MutationTimeoutException} (surfaced to HTTP callers as a
   * 504) should read that as "not confirmed", not "not applied" — the
   * mutation may still take effect later.
   */
  private <T> T submitMutation(java.util.function.Supplier<T> job) {
    final CompletableFuture<T> future = new CompletableFuture<>();
    this.mutationQueue.add(() -> {
      try {
        future.complete(job.get());
      } catch (Exception e) {
        future.completeExceptionally(e);
      }
    });
    try {
      return future.get(3, TimeUnit.SECONDS);
    } catch (TimeoutException e) {
      throw new WebServer.MutationTimeoutException("mutation timed out waiting for controller thread", e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new WebServer.MutationTimeoutException("interrupted waiting for controller thread", e);
    } catch (ExecutionException e) {
      throw new RuntimeException(e.getCause() != null ? e.getCause() : e);
    }
  }

  // ---------------------------------------------------- web UI mutations
  // (control-surface-thread only: called via submitMutation jobs)

  private void setSlotText(int index0based, String text) {
    this.slotSettings[index0based].set(text);
  }

  private void setAllSlotTexts(String[] texts) {
    for (int i = 0; i < NUM_SLOTS && i < texts.length; i++) {
      this.slotSettings[i].set(texts[i]);
    }
  }

  /**
   * Finds the slot already bound to {@code coord} (and replaces its OSC
   * address), else the first empty slot, else reports slots_full (-1).
   * Coordinate comparison reuses the SLOT regex (rather than a second,
   * coord-only pattern) by re-parsing each candidate "coord address" line.
   */
  private int bindSlot(String coord, String oscAddress) {
    final String text = coord.trim() + " " + oscAddress.trim();
    final Matcher requested = SLOT.matcher(text);
    if (!requested.matches()) {
      return -1;
    }
    final String requestedCoord = canonicalCoord(requested);
    for (int i = 0; i < NUM_SLOTS; i++) {
      final String existingText = this.slotTexts[i];
      if (existingText == null || existingText.isBlank()) {
        continue;
      }
      final Matcher existing = SLOT.matcher(existingText.trim());
      if (existing.matches() && requestedCoord.equals(canonicalCoord(existing))) {
        this.slotSettings[i].set(text);
        return i + 1;
      }
    }
    for (int i = 0; i < NUM_SLOTS; i++) {
      final String existingText = this.slotTexts[i];
      if (existingText == null || existingText.isBlank()) {
        this.slotSettings[i].set(text);
        return i + 1;
      }
    }
    return -1;
  }

  private static String canonicalCoord(Matcher slotMatch) {
    final String t = slotMatch.group(1);
    final String d = slotMatch.group(2);
    final String k = slotMatch.group(3);
    return d == null ? ("t" + t + ".k" + k) : ("t" + t + ".d" + d + ".k" + k);
  }

  private void setOscTargetPref(String newHost, int newPort) {
    this.hostSetting.set(newHost);
    this.portSetting.setRaw(newPort);
  }

  /** Traversal mirrors {@link #printInventory()}; rebuilds the volatile read-model. */
  private void buildSnapshot() {
    final List<Snapshot.Remote> remotes = new ArrayList<>();
    for (int t = 0; t < NUM_TRACKS; t++) {
      final Track track = this.trackBank.getItemAt(t);
      if (!track.exists().get()) {
        continue;
      }
      final String trackName = track.name().get();
      for (int k = 0; k < NUM_KNOBS; k++) {
        final RemoteControl knob = this.trackKnobs[t][k];
        if (!knob.exists().get()) {
          continue;
        }
        remotes.add(new Snapshot.Remote(
          "t" + (t + 1) + ".k" + (k + 1),
          trackName,
          null,
          knob.name().get(),
          this.trackBindings[t][k]));
      }
      for (int d = 0; d < NUM_DEVICES; d++) {
        for (int k = 0; k < NUM_KNOBS; k++) {
          final RemoteControl knob = this.knobs[t][d][k];
          if (!knob.exists().get()) {
            continue;
          }
          remotes.add(new Snapshot.Remote(
            "t" + (t + 1) + ".d" + (d + 1) + ".k" + (k + 1),
            trackName,
            this.deviceNames[t][d] == null ? "?" : this.deviceNames[t][d],
            knob.name().get(),
            this.bindings[t][d][k]));
        }
      }
    }

    final List<String> slots = new ArrayList<>(NUM_SLOTS);
    for (int i = 0; i < NUM_SLOTS; i++) {
      slots.add(this.slotTexts[i] == null ? "" : this.slotTexts[i]);
    }

    final Snapshot.OscTarget oscTarget =
      new Snapshot.OscTarget(this.targetHost, this.targetPort, this.totalSends);

    final int httpPort = this.webServer == null ? -1 : this.webServer.getPort();
    this.snapshot = new Snapshot(remotes, slots, oscTarget, this.chromatikEnabled, httpPort);
  }

  private void rebuildBindings() {
    for (int t = 0; t < NUM_TRACKS; t++) {
      java.util.Arrays.fill(this.trackBindings[t], null);
      for (int d = 0; d < NUM_DEVICES; d++) {
        java.util.Arrays.fill(this.bindings[t][d], null);
      }
    }
    for (String text : this.slotTexts) {
      if (text == null || text.isBlank()) {
        continue;
      }
      final Matcher m = SLOT.matcher(text.trim());
      if (!m.matches()) {
        host.errorln("OSC Bridge: bad mapping (want: t1.k1 /osc/path or t1.d1.k1 /osc/path): " + text);
        continue;
      }
      final int t = Integer.parseInt(m.group(1)) - 1;
      final int k = Integer.parseInt(m.group(3)) - 1;
      final String path = m.group(4);
      if (t < 0 || t >= NUM_TRACKS || k < 0 || k >= NUM_KNOBS) {
        host.errorln("OSC Bridge: mapping out of range (max t" + NUM_TRACKS
          + ".k" + NUM_KNOBS + "): " + text);
        continue;
      }
      if (m.group(2) == null) {
        this.trackBindings[t][k] = path;
        // push current value so the receiver syncs on bind
        send(path, (float) this.trackLastValues[t][k]);
      } else {
        final int d = Integer.parseInt(m.group(2)) - 1;
        if (d < 0 || d >= NUM_DEVICES) {
          host.errorln("OSC Bridge: device out of range (max d" + NUM_DEVICES + "): " + text);
          continue;
        }
        this.bindings[t][d][k] = path;
        send(path, (float) this.lastValues[t][d][k]);
      }
    }
  }

  private long mappingsFileLastModified() {
    final java.io.File f = this.mappingsPath.toFile();
    return f.exists() ? f.lastModified() : 0L;
  }

  /** Checked every 4th {@link #tick()} (~1000ms cadence), preserved from the original design. */
  private void watchMappingsFile() {
    try {
      final long modified = mappingsFileLastModified();
      if (modified != this.mappingsLastModified) {
        this.mappingsLastModified = modified;
        if (modified != 0) {
          applyMappingsFile();
        }
      }
    } catch (Exception e) {
      host.errorln("OSC Bridge: mappings watch failed: " + e.getMessage());
    }
  }

  /**
   * File fully replaces the 16 slots via SettableStringValue.set() — the
   * existing per-slot observers pick it up and call rebuildBindings(), so
   * validation/error paths are not duplicated here.
   */
  private void applyMappingsFile() {
    try {
      final java.util.List<String> lines = new java.util.ArrayList<>();
      for (String rawLine : java.nio.file.Files.readAllLines(this.mappingsPath)) {
        final String line = rawLine.trim();
        if (line.isEmpty() || line.startsWith("#")) {
          continue;
        }
        lines.add(line);
      }
      final int applied = Math.min(lines.size(), NUM_SLOTS);
      for (int i = 0; i < NUM_SLOTS; i++) {
        this.slotSettings[i].set(i < applied ? lines.get(i) : "");
      }
      final int dropped = lines.size() - applied;
      if (dropped > 0) {
        host.errorln("OSC Bridge: mappings.txt has " + lines.size() + " mappings, only the "
          + "first " + NUM_SLOTS + " were applied, " + dropped + " dropped");
      }
      host.showPopupNotification(
        "OSC Bridge: applied " + applied + " mappings from mappings.txt");

      final StringBuilder ack = new StringBuilder();
      ack.append("Applied ").append(applied).append(" mappings from mappings.txt\n");
      for (int i = 0; i < applied; i++) {
        ack.append(lines.get(i)).append("\n");
      }
      if (dropped > 0) {
        ack.append(dropped).append(" mapping(s) dropped (max ").append(NUM_SLOTS).append("):\n");
        for (int i = applied; i < lines.size(); i++) {
          ack.append(lines.get(i)).append("\n");
        }
      }
      emit(ack.toString(), "mappings-applied.txt");
    } catch (Exception e) {
      host.errorln("OSC Bridge: could not apply mappings.txt: " + e.getMessage());
      emit("Error applying mappings.txt: " + e.getMessage(), "mappings-applied.txt");
    }
  }

  private void printInventory() {
    final StringBuilder out = new StringBuilder("=== OSC Bridge remotes inventory ===\n");
    int shown = 0;
    for (int t = 0; t < NUM_TRACKS; t++) {
      final Track track = this.trackBank.getItemAt(t);
      if (!track.exists().get()) {
        continue;
      }
      for (int k = 0; k < NUM_KNOBS; k++) {
        final RemoteControl knob = this.trackKnobs[t][k];
        if (!knob.exists().get()) {
          continue;
        }
        final String bound = this.trackBindings[t][k];
        out.append(String.format("t%d.k%d     %-20s %-20s %-16s %s%n",
          t + 1, k + 1,
          trunc(track.name().get()), "(track)", trunc(knob.name().get()),
          bound == null ? "" : "-> " + bound));
        shown++;
      }
      for (int d = 0; d < NUM_DEVICES; d++) {
        for (int k = 0; k < NUM_KNOBS; k++) {
          final RemoteControl knob = this.knobs[t][d][k];
          if (!knob.exists().get()) {
            continue;
          }
          final String bound = this.bindings[t][d][k];
          out.append(String.format("t%d.d%d.k%d  %-20s %-20s %-16s %s%n",
            t + 1, d + 1, k + 1,
            trunc(track.name().get()), deviceName(t, d), trunc(knob.name().get()),
            bound == null ? "" : "-> " + bound));
          shown++;
        }
      }
    }
    out.append("=== ").append(shown).append(" remotes (banks: ").append(NUM_TRACKS)
      .append(" tracks x ").append(NUM_DEVICES).append(" devices; deeper items not shown) ===");
    emit(out.toString(), "remotes.txt");
  }

  /** println goes to the controller console; the file copy makes output readable by tooling. */
  private void emit(String text, String fileName) {
    for (String line : text.split("\n")) {
      host.println(line);
    }
    try {
      final java.nio.file.Path dir =
        java.nio.file.Paths.get(System.getProperty("user.home"), ".bitwig-osc-bridge");
      java.nio.file.Files.createDirectories(dir);
      java.nio.file.Files.writeString(dir.resolve(fileName), text + "\n");
    } catch (Exception e) {
      host.errorln("OSC Bridge: could not write " + fileName + ": " + e.getMessage());
    }
  }

  private String deviceName(int t, int d) {
    return trunc(this.deviceNames[t][d] == null ? "?" : this.deviceNames[t][d]);
  }

  private void printStats() {
    final long elapsed = Math.max(1, System.currentTimeMillis() - this.statsSinceMs);
    final StringBuilder out =
      new StringBuilder("=== OSC Bridge send stats (" + (elapsed / 1000.0) + "s window) ===\n");
    for (int t = 0; t < NUM_TRACKS; t++) {
      for (int k = 0; k < NUM_KNOBS; k++) {
        final long count = this.trackCounts[t][k];
        if (count > 0) {
          out.append(String.format("t%d.k%d     %d updates, %.1f/sec -> %s%n",
            t + 1, k + 1, count, count * 1000.0 / elapsed,
            this.trackBindings[t][k]));
          this.trackCounts[t][k] = 0;
        }
      }
      for (int d = 0; d < NUM_DEVICES; d++) {
        for (int k = 0; k < NUM_KNOBS; k++) {
          final long count = this.updateCounts[t][d][k];
          if (count > 0) {
            out.append(String.format("t%d.d%d.k%d  %d updates, %.1f/sec -> %s%n",
              t + 1, d + 1, k + 1, count, count * 1000.0 / elapsed,
              this.bindings[t][d][k]));
            this.updateCounts[t][d][k] = 0;
          }
        }
      }
    }
    this.statsSinceMs = System.currentTimeMillis();
    emit(out.toString(), "stats.txt");
  }

  private static String trunc(String s) {
    if (s == null) {
      return "";
    }
    return s.length() <= 20 ? s : s.substring(0, 19) + "…";
  }

  /** Must only run synchronously inside init() — a host API restriction. */
  private void connect() {
    try {
      this.osc = this.oscModule.connectToUdpServer(this.targetHost, this.targetPort, null);
      rebuildBindings();
    } catch (Exception e) {
      this.osc = null;
      host.errorln("OSC Bridge: cannot open OSC connection to " + this.targetHost
        + ":" + this.targetPort + " — " + e.getMessage());
    }
  }

  private void notifyRestartNeeded() {
    host.showPopupNotification(
      "OSC Bridge: target changed to " + this.targetHost + ":" + this.targetPort
        + " — re-enable the controller to apply");
  }

  private void send(String address, Object... args) {
    final OscConnection connection = this.osc;
    if (connection == null) {
      return;
    }
    try {
      connection.sendMessage(address, args);
      this.totalSends++;
    } catch (Exception e) {
      host.errorln("OSC Bridge: send failed (" + address + "): " + e.getMessage());
    }
  }
}
