package dev.oveddan.oscbridge;

import java.util.UUID;

import com.bitwig.extension.api.PlatformType;
import com.bitwig.extension.controller.AutoDetectionMidiPortNamesList;
import com.bitwig.extension.controller.ControllerExtensionDefinition;
import com.bitwig.extension.controller.api.ControllerHost;

public class OscBridgeExtensionDefinition extends ControllerExtensionDefinition {

  private static final UUID EXTENSION_ID = UUID.fromString("7b0af0e2-3c91-4d2a-9f5e-1a6c8d24b901");

  @Override
  public String getName() {
    return "OSC Bridge";
  }

  @Override
  public String getAuthor() {
    return "Dan Oved";
  }

  @Override
  public String getVersion() {
    return "0.1.0";
  }

  @Override
  public UUID getId() {
    return EXTENSION_ID;
  }

  @Override
  public String getHardwareVendor() {
    return "lx-mcp";
  }

  @Override
  public String getHardwareModel() {
    return "OSC Bridge";
  }

  @Override
  public int getRequiredAPIVersion() {
    return 18;
  }

  @Override
  public int getNumMidiInPorts() {
    return 0;
  }

  @Override
  public int getNumMidiOutPorts() {
    return 0;
  }

  @Override
  public void listAutoDetectionMidiPortNames(AutoDetectionMidiPortNamesList list, PlatformType platformType) {
    // No hardware — added manually in Settings > Controllers
  }

  @Override
  public OscBridgeExtension createInstance(ControllerHost host) {
    return new OscBridgeExtension(this, host);
  }
}
