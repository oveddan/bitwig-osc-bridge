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
import com.bitwig.extension.controller.api.CursorDeviceFollowMode;
import com.bitwig.extension.controller.api.CursorRemoteControlsPage;
import com.bitwig.extension.controller.api.CursorTrack;
import com.bitwig.extension.controller.api.Device;
import com.bitwig.extension.controller.api.DeviceBank;
import com.bitwig.extension.controller.api.DeviceChain;
import com.bitwig.extension.controller.api.DocumentState;
import com.bitwig.extension.controller.api.PinnableCursorDevice;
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
 * Slot syntax: t<track>.d<device>.p<page>.k<knob> <osc path>   (1-based
 * indices; .d<device> and .p<page> are both optional — omitted device means
 * a track-level remote, omitted page means page 1)
 * e.g.  t3.d1.k2 /lx/modulation/Globals/macro2 (page 1)
 * e.g.  t3.d1.p2.k1 /lx/modulation/Globals/macro3 (page 2)
 * Each track and each device exposes NUM_PAGES independent, named remote-
 * controls page cursors (t<track>-page-<n> / t<track>-d<device>-page-<n>),
 * so all pages are always live and addressable regardless of which page is
 * selected in Bitwig's UI.
 * Probes reach nested devices (Grid FX chains etc.) that the static banks
 * above cannot address: p<probe>.k<knob> <osc path>, e.g. p1.k3 /lx/foo —
 * see the "probes" section of the web UI to capture the current Bitwig
 * device selection into a probe slot.
 * Use the "Print remotes" button (controller preferences) to dump the
 * coordinate inventory to the controller console.
 */
public class OscBridgeExtension extends ControllerExtension {

  private static final int NUM_TRACKS = 32;
  private static final int NUM_DEVICES = 8;
  private static final int NUM_KNOBS = 8;
  private static final int NUM_PAGES = 4;
  private static final int NUM_SLOTS = 16;
  private static final int NUM_PROBES = 8;

  // t3.k1 = track-level remote (page 1); t3.d2.k1 = device-level remote (page 1);
  // t3.p2.k1 / t3.d2.p2.k1 = page 2 (and beyond) of the same;
  // p1.k1 = probe remote (follow-selection cursor, reaches nested devices)
  // Group numbers: 1=track, 2=device, 3=page, 4=probe, 5=knob, 6=osc path.
  private static final Pattern SLOT =
    Pattern.compile("^(?:t(\\d+)(?:\\.d(\\d+))?(?:\\.p(\\d+))?|p(\\d+))\\.k(\\d+)\\s+(/\\S+)$");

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
  // Set once startWebServer() has bound successfully (may differ from the
  // "HTTP Port" preference — see startWebServer()); null until then, read by
  // openWebUi().
  private volatile String webUiUrl;
  // Set by the daemon thread spawned in openWebUi() when the browser launch
  // fails; drained and reported (errorln/popup) from tick() on the
  // control-surface thread, since Bitwig API calls are not safe off it.
  private volatile String openBrowserError;

  private TrackBank trackBank;
  // device-level remotes: [track][device][page][knob]
  private final RemoteControl[][][][] knobs =
    new RemoteControl[NUM_TRACKS][NUM_DEVICES][NUM_PAGES][NUM_KNOBS];
  private final String[][][][] bindings =
    new String[NUM_TRACKS][NUM_DEVICES][NUM_PAGES][NUM_KNOBS];
  private final double[][][][] lastValues =
    new double[NUM_TRACKS][NUM_DEVICES][NUM_PAGES][NUM_KNOBS];
  // one independent, named cursor per (track, device, page) — see class javadoc
  private final CursorRemoteControlsPage[][][] devicePages =
    new CursorRemoteControlsPage[NUM_TRACKS][NUM_DEVICES][NUM_PAGES];
  private final String[] slotTexts = new String[NUM_SLOTS];
  private final SettableStringValue[] slotSettings = new SettableStringValue[NUM_SLOTS];
  private final String[][] deviceNames = new String[NUM_TRACKS][NUM_DEVICES];

  private java.nio.file.Path mappingsPath;
  private long mappingsLastModified;

  // track-level remote pages (t3.k1), separate from per-device pages: [track][page][knob]
  private final RemoteControl[][][] trackKnobs = new RemoteControl[NUM_TRACKS][NUM_PAGES][NUM_KNOBS];
  private final String[][][] trackBindings = new String[NUM_TRACKS][NUM_PAGES][NUM_KNOBS];
  private final double[][][] trackLastValues = new double[NUM_TRACKS][NUM_PAGES][NUM_KNOBS];
  private final long[][][] trackCounts = new long[NUM_TRACKS][NUM_PAGES][NUM_KNOBS];
  // one independent, named cursor per (track, page) — see class javadoc
  private final CursorRemoteControlsPage[][] trackPages =
    new CursorRemoteControlsPage[NUM_TRACKS][NUM_PAGES];

  // update-rate measurement, dumped by the "Print OSC stats" button
  private final long[][][][] updateCounts =
    new long[NUM_TRACKS][NUM_DEVICES][NUM_PAGES][NUM_KNOBS];
  private long statsSinceMs = 0;

  // Probes: follow-selection CursorTrack + PinnableCursorDevice pairs,
  // pinnable to any device (including nested Grid FX chains) the user
  // selects in Bitwig. See class javadoc "p<probe>.k<knob>" slot syntax.
  private final CursorTrack[] probeTracks = new CursorTrack[NUM_PROBES];
  private final PinnableCursorDevice[] probeDevices = new PinnableCursorDevice[NUM_PROBES];
  private final DeviceChain[] probeChains = new DeviceChain[NUM_PROBES];
  private final CursorRemoteControlsPage[] probePages = new CursorRemoteControlsPage[NUM_PROBES];
  private final RemoteControl[][] probeKnobs = new RemoteControl[NUM_PROBES][NUM_KNOBS];
  private final String[][] probeBindings = new String[NUM_PROBES][NUM_KNOBS];
  private final double[][] lastProbeValues = new double[NUM_PROBES][NUM_KNOBS];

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
    prefs.getSignalSetting("Open in browser", "Web UI", "Open")
      .addSignalObserver(this::openWebUi);

    this.trackBank = host.createTrackBank(NUM_TRACKS, 0, 0);
    for (int t = 0; t < NUM_TRACKS; t++) {
      final Track track = this.trackBank.getItemAt(t);
      track.exists().markInterested();
      track.name().markInterested();
      // NUM_PAGES independent, named page cursors — unlike the follow-UI-selection
      // overload, these don't retarget when the user flips pages in Bitwig.
      for (int p = 0; p < NUM_PAGES; p++) {
        final int ti = t, pi = p;
        final CursorRemoteControlsPage trackPage =
          track.createCursorRemoteControlsPage("t" + t + "-page-" + p, NUM_KNOBS, "");
        trackPage.selectedPageIndex().markInterested();
        trackPage.pageCount().markInterested();
        trackPage.getName().markInterested();
        this.trackPages[t][p] = trackPage;
        for (int k = 0; k < NUM_KNOBS; k++) {
          final int ki = k;
          final RemoteControl knob = trackPage.getParameter(k);
          this.trackKnobs[t][p][k] = knob;
          knob.exists().markInterested();
          knob.name().markInterested();
          knob.modulatedValue().addValueObserver(value -> {
            this.trackLastValues[ti][pi][ki] = value;
            final String path = this.trackBindings[ti][pi][ki];
            // Only stream while the cursor is actually parked on page pi — an
            // unparked cursor (e.g. still settling, or the page doesn't
            // exist) would otherwise stream whatever page Bitwig clamped it
            // to (usually page 1) under this coord's path.
            if (path != null && this.trackPages[ti][pi].selectedPageIndex().get() == pi) {
              this.trackCounts[ti][pi][ki]++;
              send(path, (float) value);
            }
          });
        }
      }
      final DeviceBank deviceBank = track.createDeviceBank(NUM_DEVICES);
      for (int d = 0; d < NUM_DEVICES; d++) {
        final int tn = t, dn = d;
        final Device device = deviceBank.getDevice(d);
        device.exists().markInterested();
        device.name().addValueObserver(name -> this.deviceNames[tn][dn] = name);
        for (int p = 0; p < NUM_PAGES; p++) {
          final int ti = t, di = d, pi = p;
          final CursorRemoteControlsPage page = device.createCursorRemoteControlsPage(
            "t" + t + "-d" + d + "-page-" + p, NUM_KNOBS, "");
          page.selectedPageIndex().markInterested();
          page.pageCount().markInterested();
          page.getName().markInterested();
          this.devicePages[t][d][p] = page;
          for (int k = 0; k < NUM_KNOBS; k++) {
            final int ki = k;
            final RemoteControl knob = page.getParameter(k);
            this.knobs[t][d][p][k] = knob;
            knob.exists().markInterested();
            knob.name().markInterested();
            knob.modulatedValue().addValueObserver(value -> {
              this.lastValues[ti][di][pi][ki] = value;
              final String path = this.bindings[ti][di][pi][ki];
              // Gate the send on the cursor being parked on page pi — see the
              // matching comment on the track-page observer above.
              if (path != null && this.devicePages[ti][di][pi].selectedPageIndex().get() == pi) {
                this.updateCounts[ti][di][pi][ki]++;
                send(path, (float) value);
              }
            });
          }
        }
      }
    }

    // Probes: 8 follow-selection cursor pairs, pinnable to any device
    // (however deeply nested) the user selects in Bitwig.
    for (int i = 0; i < NUM_PROBES; i++) {
      final int pi = i;
      final CursorTrack probeTrack = host.createCursorTrack(
        "probe-track-" + i, "Probe " + (i + 1) + " Track", 0, 0, true);
      probeTrack.isPinned().markInterested();
      probeTrack.name().markInterested();
      this.probeTracks[i] = probeTrack;

      final PinnableCursorDevice probeDevice = probeTrack.createCursorDevice(
        "probe-device-" + i, "Probe " + (i + 1), 0, CursorDeviceFollowMode.FOLLOW_SELECTION);
      probeDevice.isPinned().markInterested();
      probeDevice.name().markInterested();
      probeDevice.exists().markInterested();
      probeDevice.presetName().markInterested();
      this.probeDevices[i] = probeDevice;

      final DeviceChain probeChain = probeDevice.deviceChain();
      probeChain.name().markInterested();
      this.probeChains[i] = probeChain;

      final CursorRemoteControlsPage probePage =
        probeDevice.createCursorRemoteControlsPage("probe-page-" + i, NUM_KNOBS, "");
      probePage.pageNames().markInterested();
      probePage.pageCount().markInterested();
      probePage.selectedPageIndex().markInterested();
      probePage.getName().markInterested();
      this.probePages[i] = probePage;

      for (int k = 0; k < NUM_KNOBS; k++) {
        final int ki = k;
        final RemoteControl knob = probePage.getParameter(k);
        this.probeKnobs[i][k] = knob;
        knob.exists().markInterested();
        knob.name().markInterested();
        knob.modulatedValue().addValueObserver(value -> {
          this.lastProbeValues[pi][ki] = value;
          final String path = this.probeBindings[pi][ki];
          if (path != null) {
            send(path, (float) value);
          }
        });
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
        this::captureProbe,
        this::releaseProbe,
        this::setProbePage,
        SLOT,
        NUM_SLOTS,
        NUM_PROBES,
        this.chromatikClient);
      final int boundPort = this.webServer.getPort();
      final String url = "http://127.0.0.1:" + boundPort + "/";
      this.webUiUrl = url;
      host.showPopupNotification("OSC Bridge web UI → " + url);
      StatusFile.write(
        ProcessHandle.current().pid(), boundPort, url, System.currentTimeMillis());
    } catch (Exception e) {
      host.errorln("OSC Bridge: could not start web server: " + e.getMessage());
    }
  }

  /**
   * "Open in browser" button (Preferences > Web UI). Signal observers run on
   * the control-surface thread, and the actual launch (see
   * {@link #launchBrowser(String)}) can block for seconds — a ProcessBuilder
   * wait, or AWT toolkit init, which on Linux can mean spinning up a
   * GTK/X11 connection and can hang outright with an unreachable DISPLAY.
   * That thread drives every enabled controller's I/O in Bitwig, so the
   * whole launch is pushed onto a short-lived daemon thread; this method
   * itself only reads the cached URL and must never throw. Failures are
   * stashed in {@link #openBrowserError} and reported from {@link #tick()}
   * on the control-surface thread, since showPopupNotification()/errorln()
   * are Bitwig API calls that aren't safe to call from elsewhere.
   */
  private void openWebUi() {
    final String url = this.webUiUrl;
    if (url == null) {
      host.showPopupNotification("OSC Bridge web UI is not running");
      return;
    }
    final Thread t = new Thread(() -> {
      final String error = launchBrowser(url);
      if (error != null) {
        this.openBrowserError = error;
      }
    }, "osc-bridge-open-browser");
    t.setDaemon(true);
    t.start();
  }

  /**
   * Shells out to the OS's native "open URL" command first (java.base only —
   * no AWT dependency, and AWT's actual availability inside the controller
   * host process isn't verified). Only if that fails — binary missing OR the
   * launcher itself reports a nonzero exit (e.g. xdg-open with no MIME
   * handler configured) — do we fall back to java.awt.Desktop, guarded
   * against Throwable (including NoClassDefFoundError) since Bitwig's
   * bundled JVM includes java.desktop but whether it initializes here (and
   * how long that takes) is unknown. Runs entirely on the daemon thread
   * spawned by {@link #openWebUi()}, so blocking here is safe. Returns null
   * on success, otherwise a description combining both attempts' failures.
   */
  private static String launchBrowser(String url) {
    final String processError = tryProcessBuilder(url);
    if (processError == null) {
      return null;
    }
    final String desktopError = tryDesktop(url);
    if (desktopError == null) {
      return null;
    }
    return processError + "; " + desktopError;
  }

  private static String tryProcessBuilder(String url) {
    try {
      final String os = System.getProperty("os.name", "").toLowerCase();
      final ProcessBuilder pb;
      if (os.contains("mac")) {
        pb = new ProcessBuilder("open", url);
      } else if (os.contains("win")) {
        pb = new ProcessBuilder("rundll32", "url.dll,FileProtocolHandler", url);
      } else {
        pb = new ProcessBuilder("xdg-open", url);
      }
      // Discard the child's stdout/stderr: the default is a PIPE with no
      // reader, and a chatty browser (xdg-open may exec it directly on some
      // Linux setups) can fill the 64KB buffer and block once we wait below.
      pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
      pb.redirectError(ProcessBuilder.Redirect.DISCARD);
      final Process process = pb.start();
      // A launcher that's still alive past the timeout is not a failure —
      // some browsers/wrapper scripts legitimately stay attached to the
      // child process — so only a completed, nonzero exit counts as one.
      final boolean finished = process.waitFor(10, TimeUnit.SECONDS);
      if (!finished) {
        return null;
      }
      final int exit = process.exitValue();
      return exit == 0 ? null : ("launcher exited with status " + exit);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return "interrupted while waiting for launcher";
    } catch (Exception e) {
      return describeFailure(e);
    }
  }

  private static String tryDesktop(String url) {
    try {
      if (java.awt.Desktop.isDesktopSupported()
        && java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE)) {
        java.awt.Desktop.getDesktop().browse(java.net.URI.create(url));
        return null;
      }
      return "no way to open a browser on this platform";
    } catch (Throwable t) {
      return describeFailure(t);
    }
  }

  /** Throwable.getMessage() can be null (e.g. some NoClassDefFoundError); fall back to the class name. */
  private static String describeFailure(Throwable t) {
    final String message = t.getMessage();
    return message != null ? message : t.getClass().getName();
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
      reportOpenBrowserError();
      pinRemoteControlsPages();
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

  /**
   * Independent {@code CursorRemoteControlsPage} cursors start wherever Bitwig
   * puts them; this idempotently parks cursor {@code p} on page index
   * {@code p} every tick, self-healing if Bitwig moves it (e.g. the user
   * deletes an earlier page). Control-surface-thread only.
   */
  private void pinRemoteControlsPages() {
    for (int t = 0; t < NUM_TRACKS; t++) {
      for (int p = 0; p < NUM_PAGES; p++) {
        pinPage(this.trackPages[t][p], p);
      }
      for (int d = 0; d < NUM_DEVICES; d++) {
        for (int p = 0; p < NUM_PAGES; p++) {
          pinPage(this.devicePages[t][d][p], p);
        }
      }
    }
  }

  private static void pinPage(CursorRemoteControlsPage page, int p) {
    if (page.pageCount().get() > p && page.selectedPageIndex().get() != p) {
      page.selectedPageIndex().set(p);
    }
  }

  /**
   * A page-cursor slot is listable in the snapshot/inventory iff the page it
   * targets actually exists (page 0 is assumed to always exist; deeper pages
   * require {@code pageCount() > p}) and the cursor has already been parked
   * there by {@link #pinRemoteControlsPages()} — avoids duplicate/wrong
   * listings during the first few ticks after an independent cursor is
   * created, before it has settled onto its target page.
   */
  private static boolean pageIsListable(CursorRemoteControlsPage page, int p) {
    if (!(p == 0 || p < page.pageCount().get())) {
      return false;
    }
    return page.selectedPageIndex().get() == p;
  }

  private void drainMutationQueue() {
    Runnable job;
    while ((job = this.mutationQueue.poll()) != null) {
      job.run();
    }
  }

  /**
   * Surfaces a browser-launch failure stashed by the daemon thread spawned in
   * {@link #openWebUi()} — see {@link #openBrowserError} for why this can't
   * just call errorln()/showPopupNotification() directly from that thread.
   */
  private void reportOpenBrowserError() {
    final String error = this.openBrowserError;
    if (error == null) {
      return;
    }
    this.openBrowserError = null;
    host.errorln("OSC Bridge: could not open web UI: " + error);
    host.showPopupNotification("OSC Bridge: could not open web UI in browser");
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

  /** Omits the ".p" segment for page 1 (absent or "1") so legacy coords stay canonical. */
  private static String canonicalCoord(Matcher slotMatch) {
    final String t = slotMatch.group(1);
    final String d = slotMatch.group(2);
    final String page = slotMatch.group(3);
    final String probe = slotMatch.group(4);
    final String k = slotMatch.group(5);
    if (probe != null) {
      return "p" + probe + ".k" + k;
    }
    final String pageSuffix = (page == null || "1".equals(page)) ? "" : (".p" + page);
    return d == null
      ? ("t" + t + pageSuffix + ".k" + k)
      : ("t" + t + ".d" + d + pageSuffix + ".k" + k);
  }

  private void setOscTargetPref(String newHost, int newPort) {
    this.hostSetting.set(newHost);
    this.portSetting.setRaw(newPort);
  }

  private void captureProbe(int index0based) {
    this.probeTracks[index0based].isPinned().set(true);
    this.probeDevices[index0based].isPinned().set(true);
  }

  private void releaseProbe(int index0based) {
    this.probeTracks[index0based].isPinned().set(false);
    this.probeDevices[index0based].isPinned().set(false);
  }

  private void setProbePage(int index0based, int pageIndex) {
    final CursorRemoteControlsPage page = this.probePages[index0based];
    final int count = page.pageCount().get();
    if (count == 0) {
      host.errorln("OSC Bridge: probe " + (index0based + 1) + " has no remote-control pages");
      return;
    }
    if (pageIndex < 0 || pageIndex >= count) {
      host.errorln("OSC Bridge: probe " + (index0based + 1) + " page " + pageIndex
        + " out of range (0.." + (count - 1) + ")");
      return;
    }
    page.selectedPageIndex().set(pageIndex);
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
      for (int p = 0; p < NUM_PAGES; p++) {
        final CursorRemoteControlsPage trackPage = this.trackPages[t][p];
        if (!pageIsListable(trackPage, p)) {
          continue;
        }
        final String pageName = trackPage.getName().get();
        final String pageSuffix = p == 0 ? "" : (".p" + (p + 1));
        for (int k = 0; k < NUM_KNOBS; k++) {
          final RemoteControl knob = this.trackKnobs[t][p][k];
          if (!knob.exists().get()) {
            continue;
          }
          remotes.add(new Snapshot.Remote(
            "t" + (t + 1) + pageSuffix + ".k" + (k + 1),
            trackName,
            null,
            p + 1,
            pageName,
            knob.name().get(),
            this.trackBindings[t][p][k]));
        }
      }
      for (int d = 0; d < NUM_DEVICES; d++) {
        for (int p = 0; p < NUM_PAGES; p++) {
          final CursorRemoteControlsPage devicePage = this.devicePages[t][d][p];
          if (!pageIsListable(devicePage, p)) {
            continue;
          }
          final String pageName = devicePage.getName().get();
          final String pageSuffix = p == 0 ? "" : (".p" + (p + 1));
          for (int k = 0; k < NUM_KNOBS; k++) {
            final RemoteControl knob = this.knobs[t][d][p][k];
            if (!knob.exists().get()) {
              continue;
            }
            remotes.add(new Snapshot.Remote(
              "t" + (t + 1) + ".d" + (d + 1) + pageSuffix + ".k" + (k + 1),
              trackName,
              this.deviceNames[t][d] == null ? "?" : this.deviceNames[t][d],
              p + 1,
              pageName,
              knob.name().get(),
              this.bindings[t][d][p][k]));
          }
        }
      }
    }

    final List<String> slots = new ArrayList<>(NUM_SLOTS);
    for (int i = 0; i < NUM_SLOTS; i++) {
      slots.add(this.slotTexts[i] == null ? "" : this.slotTexts[i]);
    }

    final List<Snapshot.Probe> probes = new ArrayList<>(NUM_PROBES);
    for (int p = 0; p < NUM_PROBES; p++) {
      final CursorTrack track = this.probeTracks[p];
      final PinnableCursorDevice device = this.probeDevices[p];
      final CursorRemoteControlsPage page = this.probePages[p];
      final List<Snapshot.ProbeKnob> knobsList = new ArrayList<>(NUM_KNOBS);
      for (int k = 0; k < NUM_KNOBS; k++) {
        final RemoteControl knob = this.probeKnobs[p][k];
        knobsList.add(new Snapshot.ProbeKnob(
          knob.name().get(), knob.exists().get(), this.probeBindings[p][k]));
      }
      probes.add(new Snapshot.Probe(
        p + 1,
        device.isPinned().get() && track.isPinned().get(),
        track.name().get(),
        this.probeChains[p].name().get(),
        device.name().get(),
        device.exists().get(),
        page.getName().get(),
        page.selectedPageIndex().get(),
        java.util.Arrays.asList(page.pageNames().get()),
        knobsList));
    }

    final Snapshot.OscTarget oscTarget =
      new Snapshot.OscTarget(this.targetHost, this.targetPort, this.totalSends);

    final int httpPort = this.webServer == null ? -1 : this.webServer.getPort();
    this.snapshot =
      new Snapshot(remotes, slots, oscTarget, this.chromatikEnabled, httpPort, probes);
  }

  private void rebuildBindings() {
    for (int t = 0; t < NUM_TRACKS; t++) {
      for (int p = 0; p < NUM_PAGES; p++) {
        java.util.Arrays.fill(this.trackBindings[t][p], null);
      }
      for (int d = 0; d < NUM_DEVICES; d++) {
        for (int p = 0; p < NUM_PAGES; p++) {
          java.util.Arrays.fill(this.bindings[t][d][p], null);
        }
      }
    }
    for (int p = 0; p < NUM_PROBES; p++) {
      java.util.Arrays.fill(this.probeBindings[p], null);
    }
    for (String text : this.slotTexts) {
      if (text == null || text.isBlank()) {
        continue;
      }
      final Matcher m = SLOT.matcher(text.trim());
      if (!m.matches()) {
        host.errorln("OSC Bridge: bad mapping (want: t1.k1 /osc/path, t1.d1.k1 /osc/path, "
          + "t1.p2.k1 /osc/path, t1.d1.p2.k1 /osc/path, or p1.k1 /osc/path): " + text);
        continue;
      }
      final int k = Integer.parseInt(m.group(5)) - 1;
      final String path = m.group(6);
      if (k < 0 || k >= NUM_KNOBS) {
        host.errorln("OSC Bridge: mapping out of range (max k" + NUM_KNOBS + "): " + text);
        continue;
      }
      if (m.group(4) != null) {
        final int probe = Integer.parseInt(m.group(4)) - 1;
        if (probe < 0 || probe >= NUM_PROBES) {
          host.errorln("OSC Bridge: probe out of range (max p" + NUM_PROBES + "): " + text);
          continue;
        }
        this.probeBindings[probe][k] = path;
        send(path, (float) this.lastProbeValues[probe][k]);
        continue;
      }
      final int t = Integer.parseInt(m.group(1)) - 1;
      if (t < 0 || t >= NUM_TRACKS) {
        host.errorln("OSC Bridge: mapping out of range (max t" + NUM_TRACKS + "): " + text);
        continue;
      }
      final String pageText = m.group(3);
      final int page = pageText == null ? 0 : (Integer.parseInt(pageText) - 1);
      if (page < 0 || page >= NUM_PAGES) {
        host.errorln("OSC Bridge: page out of range (max p" + NUM_PAGES + "): " + text);
        continue;
      }
      if (m.group(2) == null) {
        this.trackBindings[t][page][k] = path;
        // push current value so the receiver syncs on bind — but only if the
        // cursor is actually parked on this page; otherwise lastValues holds
        // whatever page the cursor is clamped to, not page `page`.
        if (this.trackPages[t][page].selectedPageIndex().get() == page) {
          send(path, (float) this.trackLastValues[t][page][k]);
        }
      } else {
        final int d = Integer.parseInt(m.group(2)) - 1;
        if (d < 0 || d >= NUM_DEVICES) {
          host.errorln("OSC Bridge: device out of range (max d" + NUM_DEVICES + "): " + text);
          continue;
        }
        this.bindings[t][d][page][k] = path;
        if (this.devicePages[t][d][page].selectedPageIndex().get() == page) {
          send(path, (float) this.lastValues[t][d][page][k]);
        }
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
      for (int p = 0; p < NUM_PAGES; p++) {
        final CursorRemoteControlsPage trackPage = this.trackPages[t][p];
        if (!pageIsListable(trackPage, p)) {
          continue;
        }
        final String pageName = trunc(trackPage.getName().get());
        final String coordPrefix = "t" + (t + 1) + (p == 0 ? "" : (".p" + (p + 1)));
        for (int k = 0; k < NUM_KNOBS; k++) {
          final RemoteControl knob = this.trackKnobs[t][p][k];
          if (!knob.exists().get()) {
            continue;
          }
          final String bound = this.trackBindings[t][p][k];
          out.append(String.format("%-14s %-20s %-20s %-14s %-16s %s%n",
            coordPrefix + ".k" + (k + 1),
            trunc(track.name().get()), "(track)", pageName, trunc(knob.name().get()),
            bound == null ? "" : "-> " + bound));
          shown++;
        }
      }
      for (int d = 0; d < NUM_DEVICES; d++) {
        for (int p = 0; p < NUM_PAGES; p++) {
          final CursorRemoteControlsPage devicePage = this.devicePages[t][d][p];
          if (!pageIsListable(devicePage, p)) {
            continue;
          }
          final String pageName = trunc(devicePage.getName().get());
          final String coordPrefix =
            "t" + (t + 1) + ".d" + (d + 1) + (p == 0 ? "" : (".p" + (p + 1)));
          for (int k = 0; k < NUM_KNOBS; k++) {
            final RemoteControl knob = this.knobs[t][d][p][k];
            if (!knob.exists().get()) {
              continue;
            }
            final String bound = this.bindings[t][d][p][k];
            out.append(String.format("%-14s %-20s %-20s %-14s %-16s %s%n",
              coordPrefix + ".k" + (k + 1),
              trunc(track.name().get()), deviceName(t, d), pageName, trunc(knob.name().get()),
              bound == null ? "" : "-> " + bound));
            shown++;
          }
        }
      }
    }
    out.append("=== ").append(shown).append(" remotes (banks: ").append(NUM_TRACKS)
      .append(" tracks x ").append(NUM_DEVICES).append(" devices; deeper items not shown) ===\n");
    out.append("=== probes ===\n");
    for (int p = 0; p < NUM_PROBES; p++) {
      final PinnableCursorDevice device = this.probeDevices[p];
      if (!device.exists().get()) {
        out.append(String.format("p%d          (no device%s)%n",
          p + 1, device.isPinned().get() ? ", pinned" : ""));
        continue;
      }
      for (int k = 0; k < NUM_KNOBS; k++) {
        final RemoteControl knob = this.probeKnobs[p][k];
        if (!knob.exists().get()) {
          continue;
        }
        final String bound = this.probeBindings[p][k];
        out.append(String.format("p%d.k%d      %-20s %-20s %-16s %s%n",
          p + 1, k + 1,
          trunc(this.probeTracks[p].name().get()), trunc(device.name().get()),
          trunc(knob.name().get()), bound == null ? "" : "-> " + bound));
      }
    }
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
      for (int p = 0; p < NUM_PAGES; p++) {
        final String coordPrefix = "t" + (t + 1) + (p == 0 ? "" : (".p" + (p + 1)));
        for (int k = 0; k < NUM_KNOBS; k++) {
          final long count = this.trackCounts[t][p][k];
          if (count > 0) {
            out.append(String.format("%-14s %d updates, %.1f/sec -> %s%n",
              coordPrefix + ".k" + (k + 1), count, count * 1000.0 / elapsed,
              this.trackBindings[t][p][k]));
            this.trackCounts[t][p][k] = 0;
          }
        }
      }
      for (int d = 0; d < NUM_DEVICES; d++) {
        for (int p = 0; p < NUM_PAGES; p++) {
          final String coordPrefix =
            "t" + (t + 1) + ".d" + (d + 1) + (p == 0 ? "" : (".p" + (p + 1)));
          for (int k = 0; k < NUM_KNOBS; k++) {
            final long count = this.updateCounts[t][d][p][k];
            if (count > 0) {
              out.append(String.format("%-14s %d updates, %.1f/sec -> %s%n",
                coordPrefix + ".k" + (k + 1), count, count * 1000.0 / elapsed,
                this.bindings[t][d][p][k]));
              this.updateCounts[t][d][p][k] = 0;
            }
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
