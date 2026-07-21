package dev.oveddan.oscbridge.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;

/**
 * Writes ~/.bitwig-osc-bridge/status.json so external tooling can discover
 * the running web server's port without parsing controller console output.
 * Written atomically (write to a tmp file, then ATOMIC_MOVE) so readers never
 * observe a partial file.
 */
public final class StatusFile {

  private static final Path DIR =
    Paths.get(System.getProperty("user.home"), ".bitwig-osc-bridge");
  private static final Path FILE = DIR.resolve("status.json");

  private StatusFile() {
  }

  public static void write(long pid, int port, String url, long startedAt) throws IOException {
    Files.createDirectories(DIR);
    final String json = Json.write(Json.obj(
      "pid", pid,
      "port", port,
      "url", url,
      "startedAt", startedAt));
    final Path tmp = DIR.resolve("status.json.tmp");
    Files.writeString(tmp, json + "\n");
    Files.move(tmp, FILE, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }

  public static void delete() {
    try {
      Files.deleteIfExists(FILE);
    } catch (IOException e) {
      // best effort — nothing meaningful to do on exit()
    }
  }
}
