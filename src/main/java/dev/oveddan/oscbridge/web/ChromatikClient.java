package dev.oveddan.oscbridge.web;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Proxies GET /osc-params from chromatik-mcp's embedded REST endpoint. Reads
 * host/port from ~/.chromatik-mcp/status.json (written by chromatik-mcp
 * itself), so this class only needs to parse that one small object.
 *
 * Not running (status file missing, unreadable, or connection refused) is
 * modeled distinctly from "disabled" — the caller (WebServer) checks the
 * extension's toggle before ever calling in here, and returns 403 itself.
 * This class only ever produces the 503 "not running" case.
 */
public final class ChromatikClient {

  /** Thrown when the file is missing/unreadable or the HTTP call fails — maps to 503. */
  public static final class NotRunningException extends Exception {
    public NotRunningException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  private static final Path STATUS_FILE =
    Paths.get(System.getProperty("user.home"), ".chromatik-mcp", "status.json");
  private static final Duration CACHE_TTL = Duration.ofSeconds(2);
  private static final Duration TIMEOUT = Duration.ofSeconds(3);

  private volatile String cachedBody;
  private volatile long cachedAt;

  // Guards the actual status.json read + HTTP round-trip. Handler threads that
  // find this held (another request already in flight) do not block on it —
  // they fall back to whatever is cached, even if past the TTL, rather than
  // pinning the HTTP server's small thread pool behind a 3s network call.
  private final ReentrantLock fetchLock = new ReentrantLock();

  /** Returns the raw JSON body of chromatik-mcp's /osc-params response. */
  public String getOscParams() throws NotRunningException {
    final long now = System.currentTimeMillis();
    // Read body then timestamp (not atomically — a tiny staleness race is
    // acceptable here: worst case we treat a just-expired cache as fresh, or
    // vice versa, for a single request).
    final String bodyAtEntry = this.cachedBody;
    final long atAtEntry = this.cachedAt;
    if (bodyAtEntry != null && (now - atAtEntry) < CACHE_TTL.toMillis()) {
      return bodyAtEntry;
    }

    if (!this.fetchLock.tryLock()) {
      // Another thread is already fetching; single-flight rather than piling
      // more blocking network calls onto the HTTP pool. Serve stale cache if
      // we have any, otherwise report not-running.
      final String stale = this.cachedBody;
      if (stale != null) {
        return stale;
      }
      throw new NotRunningException("chromatik-mcp request already in flight", null);
    }
    try {
      return fetch();
    } finally {
      this.fetchLock.unlock();
    }
  }

  private String fetch() throws NotRunningException {
    final String host;
    final int port;
    try {
      final String statusJson = Files.readString(STATUS_FILE);
      final Map<String, Object> status = Json.parseObject(statusJson);
      final Object hostVal = status.get("host");
      final Object portVal = status.get("port");
      if (!(portVal instanceof Number)) {
        throw new NotRunningException("chromatik-mcp status.json has no valid port", null);
      }
      host = hostVal == null ? "127.0.0.1" : String.valueOf(hostVal);
      port = ((Number) portVal).intValue();
    } catch (NotRunningException e) {
      throw e;
    } catch (Exception e) {
      // Catches IOException (missing/unreadable file) as well as unchecked
      // parsing failures (ClassCastException, NumberFormatException) from a
      // malformed status.json — all map to the same "not running" contract.
      throw new NotRunningException("chromatik-mcp status.json not found or invalid: "
        + e.getMessage(), e);
    }

    // HttpURLConnection rather than java.net.http.HttpClient: Bitwig's bundled
    // jlinked JVM omits the java.net.http module (only java.base + jdk.httpserver
    // of the networking modules are present), so HttpClient throws
    // ClassNotFoundException inside the controller host.
    HttpURLConnection connection = null;
    try {
      connection = (HttpURLConnection) URI.create(
        "http://" + host + ":" + port + "/osc-params").toURL().openConnection();
      connection.setConnectTimeout((int) TIMEOUT.toMillis());
      connection.setReadTimeout((int) TIMEOUT.toMillis());
      connection.setRequestMethod("GET");
      final int status = connection.getResponseCode();
      if (status != 200) {
        throw new NotRunningException("chromatik-mcp returned HTTP " + status, null);
      }
      final String body;
      try (InputStream in = connection.getInputStream()) {
        body = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      }
      this.cachedBody = body;
      this.cachedAt = System.currentTimeMillis();
      return body;
    } catch (IOException e) {
      throw new NotRunningException("could not reach chromatik-mcp at " + host + ":" + port
        + " — " + e.getMessage(), e);
    } finally {
      if (connection != null) {
        connection.disconnect();
      }
    }
  }
}
