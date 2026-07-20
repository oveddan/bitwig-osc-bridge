package dev.oveddan.oscbridge;

import com.bitwig.extension.api.opensoundcontrol.OscConnection;
import com.bitwig.extension.api.opensoundcontrol.OscModule;
import com.bitwig.extension.controller.ControllerExtension;
import com.bitwig.extension.controller.api.ControllerHost;
import com.bitwig.extension.controller.api.CursorRemoteControlsPage;
import com.bitwig.extension.controller.api.CursorTrack;
import com.bitwig.extension.controller.api.Preferences;
import com.bitwig.extension.controller.api.RemoteControl;
import com.bitwig.extension.controller.api.SettableBooleanValue;
import com.bitwig.extension.controller.api.SettableRangedValue;
import com.bitwig.extension.controller.api.SettableStringValue;
import com.bitwig.extension.controller.api.Transport;

/**
 * Streams Bitwig transport + remote controls to an OSC target, by convention
 * shaped for Chromatik/LX (tempo sync via /lx/tempo, the selected device's
 * remote-controls page onto a global "Knobs" macro modulator).
 *
 * v1 is convention-only: no mapping table, no UI beyond host preferences.
 */
public class OscBridgeExtension extends ControllerExtension {

  private static final int NUM_REMOTE_CONTROLS = 8;

  private ControllerHost host;
  private OscModule oscModule;
  private OscConnection osc;

  private String targetHost = "127.0.0.1";
  private int targetPort = 3030;
  private String macroBase = "/lx/modulation/Knobs";
  private boolean sendTempo = true;
  private boolean sendRemotes = true;

  private boolean playing = false;
  private int lastBeat = -1;
  private double bpm = -1;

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
    final SettableStringValue macroSetting =
      prefs.getStringSetting("Macro base path", "Chromatik", 60, macroBase);
    final SettableBooleanValue tempoSetting =
      prefs.getBooleanSetting("Send tempo + beat", "Chromatik", true);
    final SettableBooleanValue remotesSetting =
      prefs.getBooleanSetting("Send remote controls", "Chromatik", true);

    hostSetting.addValueObserver(value -> {
      this.targetHost = value.trim();
      reconnect();
    });
    portSetting.addRawValueObserver(value -> {
      this.targetPort = (int) value;
      reconnect();
    });
    macroSetting.addValueObserver(value -> this.macroBase = normalizeBase(value));
    tempoSetting.addValueObserver(value -> this.sendTempo = value);
    remotesSetting.addValueObserver(value -> this.sendRemotes = value);
    prefs.getSignalSetting("Connection", "OSC Target", "Reconnect")
      .addSignalObserver(this::reconnect);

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
      final int knob = i + 1;
      final RemoteControl control = remotes.getParameter(i);
      control.markInterested();
      control.value().addValueObserver(value -> {
        if (this.sendRemotes) {
          send(this.macroBase + "/macro" + knob, (float) value);
        }
      });
      control.name().markInterested();
      control.name().addValueObserver(name -> {
        if (this.sendRemotes) {
          send(this.macroBase + "/label" + knob, name);
        }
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
    } catch (Exception e) {
      this.osc = null;
      host.errorln("OSC Bridge: cannot reach " + this.targetHost + ":" + this.targetPort
        + " — " + e.getMessage());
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

  private static String normalizeBase(String base) {
    String result = base.trim();
    if (!result.startsWith("/")) {
      result = "/" + result;
    }
    while (result.endsWith("/")) {
      result = result.substring(0, result.length() - 1);
    }
    return result;
  }
}
