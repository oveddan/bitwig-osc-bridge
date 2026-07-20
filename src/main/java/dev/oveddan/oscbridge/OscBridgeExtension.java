package dev.oveddan.oscbridge;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.bitwig.extension.api.opensoundcontrol.OscConnection;
import com.bitwig.extension.api.opensoundcontrol.OscModule;
import com.bitwig.extension.controller.ControllerExtension;
import com.bitwig.extension.controller.api.ControllerHost;
import com.bitwig.extension.controller.api.CursorRemoteControlsPage;
import com.bitwig.extension.controller.api.CursorTrack;
import com.bitwig.extension.controller.api.DocumentState;
import com.bitwig.extension.controller.api.Preferences;
import com.bitwig.extension.controller.api.RemoteControl;
import com.bitwig.extension.controller.api.SettableBooleanValue;
import com.bitwig.extension.controller.api.SettableRangedValue;
import com.bitwig.extension.controller.api.SettableStringValue;
import com.bitwig.extension.controller.api.Transport;

/**
 * Streams Bitwig transport + remote controls to an OSC target (by default
 * Chromatik/LX on localhost:3030).
 *
 * Tempo/beat go to LX's fixed /lx/tempo addresses. Each of the 8 remote-control
 * knobs routes to a full OSC parameter path configured per-project in the
 * Studio I/O panel (DocumentState) — a knob can drive a macro on any modulator
 * (global, channel, or pattern level), a channel fader, or any other
 * OSC-addressable parameter. No fixed base path is assumed.
 */
public class OscBridgeExtension extends ControllerExtension {

  private static final int NUM_REMOTE_CONTROLS = 8;
  private static final Pattern MACRO_TARGET = Pattern.compile("^(.*)/macro(\\d+)$");

  private ControllerHost host;
  private OscModule oscModule;
  private OscConnection osc;

  private String targetHost = "127.0.0.1";
  private int targetPort = 3030;
  private boolean sendTempo = true;
  private boolean sendRemotes = true;

  private boolean playing = false;
  private int lastBeat = -1;
  private double bpm = -1;

  private final String[] knobTargets = new String[NUM_REMOTE_CONTROLS];
  private final double[] knobValues = new double[NUM_REMOTE_CONTROLS];
  private final boolean[] knobHasValue = new boolean[NUM_REMOTE_CONTROLS];
  private final String[] knobNames = new String[NUM_REMOTE_CONTROLS];

  protected OscBridgeExtension(OscBridgeExtensionDefinition definition, ControllerHost host) {
    super(definition, host);
  }

  @Override
  public void init() {
    this.host = getHost();
    this.oscModule = host.getOscModule();

    final Preferences prefs = host.getPreferences();

    final SettableStringValue hostSetting =
      prefs.getStringSetting("Host", "OSC Target", 40, targetHost);
    final SettableRangedValue portSetting =
      prefs.getNumberSetting("Port", "OSC Target", 1, 65535, 1, "", targetPort);
    final SettableBooleanValue tempoSetting =
      prefs.getBooleanSetting("Send tempo + beat", "Streams", true);
    final SettableBooleanValue remotesSetting =
      prefs.getBooleanSetting("Send remote controls", "Streams", true);

    hostSetting.addValueObserver(value -> {
      this.targetHost = value.trim();
      reconnect();
    });
    portSetting.addRawValueObserver(value -> {
      this.targetPort = (int) value;
      reconnect();
    });
    tempoSetting.addValueObserver(value -> this.sendTempo = value);
    remotesSetting.addValueObserver(value -> this.sendRemotes = value);
    prefs.getSignalSetting("Connection", "OSC Target", "Reconnect")
      .addSignalObserver(this::reconnect);

    // Per-project knob routing, edited in Bitwig's Studio I/O panel and saved
    // in the project file. Full OSC addresses, e.g.
    // /lx/modulation/Globals/macro1 or /lx/mixer/channel/5/fader
    final DocumentState documentState = host.getDocumentState();
    for (int i = 0; i < NUM_REMOTE_CONTROLS; i++) {
      final int index = i;
      final SettableStringValue target =
        documentState.getStringSetting("Knob " + (i + 1), "OSC Knob Targets", 60, "");
      target.addValueObserver(value -> {
        this.knobTargets[index] = normalizeTarget(value);
        pushKnob(index);
      });
    }

    final Transport transport = host.createTransport();
    transport.tempo().value().addRawValueObserver(value -> {
      this.bpm = value;
      if (this.sendTempo) {
        send("/lx/tempo/setBPM", (float) value);
      }
    });
    transport.isPlaying().addValueObserver(value -> {
      this.playing = value;
      if (!value) {
        this.lastBeat = -1;
      }
    });
    // LX expects an absolute 1-indexed beat count; Chromatik locks to it when
    // its Tempo clock source is set to OSC.
    transport.getPosition().addValueObserver(position -> {
      if (!this.playing || !this.sendTempo) {
        return;
      }
      final int beat = (int) Math.floor(position);
      if (beat >= 0 && beat != this.lastBeat) {
        this.lastBeat = beat;
        send("/lx/tempo/beat", beat + 1);
      }
    });

    final CursorTrack cursorTrack = host.createCursorTrack(0, 0);
    final var cursorDevice = cursorTrack.createCursorDevice();
    final CursorRemoteControlsPage remotes =
      cursorDevice.createCursorRemoteControlsPage(NUM_REMOTE_CONTROLS);
    for (int i = 0; i < NUM_REMOTE_CONTROLS; i++) {
      final int index = i;
      final RemoteControl control = remotes.getParameter(i);
      control.markInterested();
      control.value().addValueObserver(value -> {
        this.knobValues[index] = value;
        this.knobHasValue[index] = true;
        final String target = this.knobTargets[index];
        if (this.sendRemotes && target != null) {
          send(target, (float) value);
        }
      });
      control.name().markInterested();
      control.name().addValueObserver(name -> {
        this.knobNames[index] = name;
        sendKnobLabel(index);
      });
    }

    reconnect();
    host.showPopupNotification("OSC Bridge → " + this.targetHost + ":" + this.targetPort);
  }

  @Override
  public void flush() {
  }

  @Override
  public void exit() {
    this.osc = null;
    host.showPopupNotification("OSC Bridge stopped");
  }

  private void reconnect() {
    try {
      this.osc = this.oscModule.connectToUdpServer(this.targetHost, this.targetPort, null);
      if (this.sendTempo && this.bpm > 0) {
        send("/lx/tempo/setBPM", (float) this.bpm);
      }
      for (int i = 0; i < NUM_REMOTE_CONTROLS; i++) {
        pushKnob(i);
      }
    } catch (Exception e) {
      this.osc = null;
      host.errorln("OSC Bridge: cannot reach " + this.targetHost + ":" + this.targetPort
        + " — " + e.getMessage());
    }
  }

  /** Re-sends a knob's current value and label, e.g. after a target or connection change. */
  private void pushKnob(int index) {
    final String target = this.knobTargets[index];
    if (!this.sendRemotes || target == null) {
      return;
    }
    if (this.knobHasValue[index]) {
      send(target, (float) this.knobValues[index]);
    }
    sendKnobLabel(index);
  }

  /**
   * If the target is a macro (".../macroN"), mirror the Bitwig knob name onto the
   * modulator's matching label parameter (".../labelN"). Other targets have no
   * label convention, so nothing is sent.
   */
  private void sendKnobLabel(int index) {
    final String target = this.knobTargets[index];
    final String name = this.knobNames[index];
    if (!this.sendRemotes || target == null || name == null || name.isBlank()) {
      return;
    }
    final Matcher m = MACRO_TARGET.matcher(target);
    if (m.matches()) {
      send(m.group(1) + "/label" + m.group(2), name);
    }
  }

  private void send(String address, Object... args) {
    final OscConnection connection = this.osc;
    if (connection == null) {
      return;
    }
    try {
      connection.sendMessage(address, args);
    } catch (Exception e) {
      host.errorln("OSC Bridge: send failed (" + address + "): " + e.getMessage());
    }
  }

  private static String normalizeTarget(String target) {
    String result = target.trim();
    if (result.isEmpty()) {
      return null;
    }
    if (!result.startsWith("/")) {
      result = "/" + result;
    }
    while (result.endsWith("/")) {
      result = result.substring(0, result.length() - 1);
    }
    return result.isEmpty() ? null : result;
  }
}
