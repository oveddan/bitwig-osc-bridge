package dev.oveddan.oscbridge.web;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * Embedded HTTP server for the web UI + JSON API. Bound to 127.0.0.1 only.
 *
 * Threading: {@link #snapshotSupplier} returns the latest volatile
 * {@link Snapshot} rebuilt on the control-surface thread — HTTP handler
 * threads only ever read it, never touch Bitwig API objects. Mutations
 * (slot edits, bind, osc target) are validated on the handler thread, then
 * handed to {@link #mutationSubmitter}, which the extension wires to a
 * queue drained on the control-surface thread; handlers block up to a few
 * seconds waiting for the result.
 */
public final class WebServer {

  /** Runs a job on the control-surface thread and blocks (with a timeout) for its result. */
  @FunctionalInterface
  public interface MutationSubmitter {
    <T> T submit(Supplier<T> job) throws MutationTimeoutException;
  }

  /** Thrown by {@link MutationSubmitter#submit} when the control-surface thread doesn't
   *  drain the job in time (e.g. the controller was disabled mid-request). */
  public static final class MutationTimeoutException extends RuntimeException {
    public MutationTimeoutException(String message) {
      super(message);
    }

    public MutationTimeoutException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  private final HttpServer server;
  private final int boundPort;

  public WebServer(
      int preferredPort,
      Supplier<Snapshot> snapshotSupplier,
      MutationSubmitter mutationSubmitter,
      BiConsumer<Integer, String> setSlot, // 0-based index, raw text ("" clears)
      Consumer<String[]> setAllSlots, // exactly 16 entries
      BiFunction<String, String, Integer> bindSlot, // (coord, oscAddress) -> 1-based slot or -1 if full
      BiConsumer<String, Integer> setOscTarget,
      Consumer<Integer> captureProbe, // 0-based probe index
      Consumer<Integer> releaseProbe, // 0-based probe index
      BiConsumer<Integer, Integer> setProbePage, // (0-based probe index, 0-based page index)
      Pattern slotPattern,
      int numSlots,
      int numProbes,
      ChromatikClient chromatikClient) throws IOException {

    HttpServer bound;
    try {
      bound = HttpServer.create(new InetSocketAddress("127.0.0.1", preferredPort), 0);
    } catch (BindException e) {
      bound = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }
    this.server = bound;
    this.boundPort = this.server.getAddress().getPort();

    final ThreadFactory daemonThreads = runnable -> {
      final Thread t = new Thread(runnable, "osc-bridge-http");
      t.setDaemon(true);
      return t;
    };
    this.server.setExecutor(Executors.newFixedThreadPool(4, daemonThreads));

    this.server.createContext("/api/state", exchange -> {
      if (!requireMethod(exchange, "GET")) {
        return;
      }
      sendJson(exchange, 200, stateBody(snapshotSupplier.get()));
    });

    this.server.createContext("/api/slots", exchange -> {
      handleSlots(exchange, snapshotSupplier, mutationSubmitter, setSlot, setAllSlots,
        slotPattern, numSlots);
    });

    this.server.createContext("/api/bind", exchange -> {
      handleBind(exchange, mutationSubmitter, bindSlot, slotPattern);
    });

    this.server.createContext("/api/osc-target", exchange -> {
      handleOscTarget(exchange, mutationSubmitter, setOscTarget);
    });

    this.server.createContext("/api/probes", exchange -> {
      handleProbes(exchange, snapshotSupplier, mutationSubmitter, captureProbe, releaseProbe,
        setProbePage, numProbes);
    });

    this.server.createContext("/api/chromatik/params", exchange -> {
      handleChromatikParams(exchange, snapshotSupplier, chromatikClient);
    });

    this.server.createContext("/", exchange -> handleStatic(exchange));

    this.server.start();
  }

  public int getPort() {
    return this.boundPort;
  }

  public void stop() {
    this.server.stop(0);
  }

  // ---------------------------------------------------------------- routes

  private static Map<String, Object> stateBody(Snapshot s) {
    final List<Object> remotes = new ArrayList<>();
    for (Snapshot.Remote r : s.remotes) {
      remotes.add(Json.obj(
        "coord", r.coord(),
        "trackName", r.trackName(),
        "deviceName", r.deviceName(),
        "pageIndex", r.pageIndex(),
        "pageName", r.pageName(),
        "knobName", r.knobName(),
        "boundPath", r.boundPath()));
    }
    final List<Object> probes = new ArrayList<>();
    for (Snapshot.Probe p : s.probes) {
      final List<Object> knobs = new ArrayList<>();
      for (Snapshot.ProbeKnob k : p.knobs()) {
        knobs.add(Json.obj(
          "name", k.name(),
          "exists", k.exists(),
          "boundPath", k.boundPath()));
      }
      probes.add(Json.obj(
        "index", p.index(),
        "pinned", p.pinned(),
        "trackName", p.trackName(),
        "chainName", p.chainName(),
        "deviceName", p.deviceName(),
        "deviceExists", p.deviceExists(),
        "pageName", p.pageName(),
        "pageIndex", p.pageIndex(),
        "pageNames", p.pageNames(),
        "knobs", knobs));
    }
    return Json.obj(
      "remotes", remotes,
      "slots", s.slots,
      "osc", Json.obj(
        "host", s.osc.host(),
        "port", s.osc.port(),
        "totalSends", s.osc.totalSends()),
      "chromatikEnabled", s.chromatikEnabled,
      "httpPort", s.httpPort,
      "probes", probes);
  }

  private void handleSlots(
      HttpExchange exchange,
      Supplier<Snapshot> snapshotSupplier,
      MutationSubmitter mutationSubmitter,
      BiConsumer<Integer, String> setSlot,
      Consumer<String[]> setAllSlots,
      Pattern slotPattern,
      int numSlots) throws IOException {
    final String path = exchange.getRequestURI().getPath();
    final String remainder = path.substring("/api/slots".length());

    if (remainder.isEmpty() || remainder.equals("/")) {
      // full 16-slot replace
      if (!requireMethod(exchange, "PUT")) {
        return;
      }
      final Map<String, Object> body = readJsonBody(exchange);
      if (body == null) {
        return;
      }
      final Object slotsVal = body.get("slots");
      if (!(slotsVal instanceof List<?> list) || list.size() != numSlots) {
        sendError(exchange, 400, "invalid_body",
          "expected {\"slots\": [...]} with exactly " + numSlots + " entries");
        return;
      }
      final String[] texts = new String[numSlots];
      for (int i = 0; i < numSlots; i++) {
        final Object v = list.get(i);
        final String text = v == null ? "" : String.valueOf(v);
        if (!isValidSlotText(text, slotPattern)) {
          sendError(exchange, 400, "invalid_slot", "slot " + (i + 1) + " is invalid: " + text);
          return;
        }
        texts[i] = text;
      }
      try {
        mutationSubmitter.submit(() -> {
          setAllSlots.accept(texts);
          return null;
        });
      } catch (MutationTimeoutException e) {
        sendError(exchange, 504, "mutation_timeout", e.getMessage());
        return;
      }
      sendJson(exchange, 200, stateBody(snapshotSupplier.get()));
      return;
    }

    // /api/slots/{n}
    if (!requireMethod(exchange, "PUT")) {
      return;
    }
    final String indexPart = remainder.startsWith("/") ? remainder.substring(1) : remainder;
    final int slot1based;
    try {
      slot1based = Integer.parseInt(indexPart);
    } catch (NumberFormatException e) {
      sendError(exchange, 404, "not_found", "no such route");
      return;
    }
    if (slot1based < 1 || slot1based > numSlots) {
      sendError(exchange, 400, "invalid_slot_index",
        "slot index must be between 1 and " + numSlots);
      return;
    }
    final Map<String, Object> body = readJsonBody(exchange);
    if (body == null) {
      return;
    }
    final Object textVal = body.get("text");
    final String text = textVal == null ? "" : String.valueOf(textVal);
    if (!isValidSlotText(text, slotPattern)) {
      sendError(exchange, 400, "invalid_slot",
        "text must be blank or match 't<track>[.d<device>][.p<page>].k<knob> /osc/path' "
          + "(e.g. t1.k1, t1.d1.k2, t1.d1.p2.k1, p1.k3): " + text);
      return;
    }
    try {
      mutationSubmitter.submit(() -> {
        setSlot.accept(slot1based - 1, text);
        return null;
      });
    } catch (MutationTimeoutException e) {
      sendError(exchange, 504, "mutation_timeout", e.getMessage());
      return;
    }
    sendJson(exchange, 200, stateBody(snapshotSupplier.get()));
  }

  private void handleBind(
      HttpExchange exchange,
      MutationSubmitter mutationSubmitter,
      BiFunction<String, String, Integer> bindSlot,
      Pattern slotPattern) throws IOException {
    if (!requireMethod(exchange, "POST")) {
      return;
    }
    final Map<String, Object> body = readJsonBody(exchange);
    if (body == null) {
      return;
    }
    final Object coordVal = body.get("coord");
    final Object addressVal = body.get("oscAddress");
    if (!(coordVal instanceof String) || !(addressVal instanceof String)) {
      sendError(exchange, 400, "invalid_body", "expected {\"coord\":..., \"oscAddress\":...}");
      return;
    }
    final String coord = ((String) coordVal).trim();
    final String oscAddress = ((String) addressVal).trim();
    // reuse the same pattern the extension uses for slot text validation by
    // reconstructing an equivalent slot line, rather than duplicating the regex.
    if (!slotPattern.matcher(coord + " " + oscAddress).matches()) {
      sendError(exchange, 400, "invalid_bind",
        "coord/oscAddress do not form a valid mapping: " + coord + " " + oscAddress);
      return;
    }
    final int slot;
    try {
      slot = mutationSubmitter.submit(() -> bindSlot.apply(coord, oscAddress));
    } catch (MutationTimeoutException e) {
      sendError(exchange, 504, "mutation_timeout", e.getMessage());
      return;
    }
    if (slot < 0) {
      sendError(exchange, 409, "slots_full", "all mapping slots are in use");
      return;
    }
    sendJson(exchange, 200, Json.obj("slot", slot));
  }

  private void handleOscTarget(
      HttpExchange exchange,
      MutationSubmitter mutationSubmitter,
      BiConsumer<String, Integer> setOscTarget) throws IOException {
    if (!requireMethod(exchange, "PUT")) {
      return;
    }
    final Map<String, Object> body = readJsonBody(exchange);
    if (body == null) {
      return;
    }
    final Object hostVal = body.get("host");
    final Object portVal = body.get("port");
    if (!(hostVal instanceof String host) || host.isBlank() || !(portVal instanceof Number)) {
      sendError(exchange, 400, "invalid_body", "expected {\"host\":\"...\", \"port\": 1-65535}");
      return;
    }
    final int port = ((Number) portVal).intValue();
    if (port < 1 || port > 65535) {
      sendError(exchange, 400, "invalid_port", "port must be between 1 and 65535");
      return;
    }
    try {
      mutationSubmitter.submit(() -> {
        setOscTarget.accept(host.trim(), port);
        return null;
      });
    } catch (MutationTimeoutException e) {
      sendError(exchange, 504, "mutation_timeout", e.getMessage());
      return;
    }
    sendJson(exchange, 200, Json.obj("restartRequired", true));
  }

  /**
   * Routes {@code /api/probes/{n}/capture}, {@code /release}, and {@code /page}.
   * {@code n} is a 1-based probe number, validated against {@code numProbes}
   * before any mutation is submitted.
   */
  private void handleProbes(
      HttpExchange exchange,
      Supplier<Snapshot> snapshotSupplier,
      MutationSubmitter mutationSubmitter,
      Consumer<Integer> captureProbe,
      Consumer<Integer> releaseProbe,
      BiConsumer<Integer, Integer> setProbePage,
      int numProbes) throws IOException {
    final String path = exchange.getRequestURI().getPath();
    final String remainder = path.substring("/api/probes".length());
    final String trimmed = remainder.startsWith("/") ? remainder.substring(1) : remainder;
    final String[] parts = trimmed.split("/", 2);
    if (parts.length != 2 || parts[0].isEmpty()) {
      sendError(exchange, 404, "not_found", "no such route");
      return;
    }
    final int probe1based;
    try {
      probe1based = Integer.parseInt(parts[0]);
    } catch (NumberFormatException e) {
      sendError(exchange, 404, "not_found", "no such route");
      return;
    }
    if (probe1based < 1 || probe1based > numProbes) {
      sendError(exchange, 404, "not_found",
        "probe index must be between 1 and " + numProbes);
      return;
    }
    final int probe0based = probe1based - 1;
    final String action = parts[1];

    switch (action) {
      case "capture" -> {
        if (!requireMethod(exchange, "POST")) {
          return;
        }
        try {
          mutationSubmitter.submit(() -> {
            captureProbe.accept(probe0based);
            return null;
          });
        } catch (MutationTimeoutException e) {
          sendError(exchange, 504, "mutation_timeout", e.getMessage());
          return;
        }
        sendJson(exchange, 200, Json.obj("ok", true));
      }
      case "release" -> {
        if (!requireMethod(exchange, "POST")) {
          return;
        }
        try {
          mutationSubmitter.submit(() -> {
            releaseProbe.accept(probe0based);
            return null;
          });
        } catch (MutationTimeoutException e) {
          sendError(exchange, 504, "mutation_timeout", e.getMessage());
          return;
        }
        sendJson(exchange, 200, Json.obj("ok", true));
      }
      case "page" -> {
        if (!requireMethod(exchange, "PUT")) {
          return;
        }
        final Map<String, Object> body = readJsonBody(exchange);
        if (body == null) {
          return;
        }
        final Object indexVal = body.get("index");
        if (!(indexVal instanceof Number)) {
          sendError(exchange, 400, "invalid_body", "expected {\"index\": 0-based page index}");
          return;
        }
        final int pageIndex = ((Number) indexVal).intValue();
        if (pageIndex < 0) {
          sendError(exchange, 400, "invalid_index", "index must be >= 0");
          return;
        }
        try {
          mutationSubmitter.submit(() -> {
            setProbePage.accept(probe0based, pageIndex);
            return null;
          });
        } catch (MutationTimeoutException e) {
          sendError(exchange, 504, "mutation_timeout", e.getMessage());
          return;
        }
        sendJson(exchange, 200, Json.obj("ok", true));
      }
      default -> sendError(exchange, 404, "not_found", "no such route");
    }
  }

  private void handleChromatikParams(
      HttpExchange exchange,
      Supplier<Snapshot> snapshotSupplier,
      ChromatikClient chromatikClient) throws IOException {
    if (!requireMethod(exchange, "GET")) {
      return;
    }
    if (!snapshotSupplier.get().chromatikEnabled) {
      sendError(exchange, 403, "disabled", "Chromatik integration is disabled in preferences");
      return;
    }
    try {
      final String body = chromatikClient.getOscParams();
      sendRawJson(exchange, 200, body);
    } catch (ChromatikClient.NotRunningException e) {
      sendError(exchange, 503, "chromatik_not_running", e.getMessage());
    }
  }

  private void handleStatic(HttpExchange exchange) throws IOException {
    if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
      sendError(exchange, 405, "method_not_allowed", "expected GET");
      return;
    }
    String path = exchange.getRequestURI().getPath();
    if (path.equals("/")) {
      path = "/index.html";
    }
    if (path.contains("..")) {
      sendError(exchange, 400, "invalid_path", "invalid path");
      return;
    }
    final String resourcePath = "/web" + path;
    try (InputStream in = WebServer.class.getResourceAsStream(resourcePath)) {
      if (in == null) {
        sendError(exchange, 404, "not_found", "no such resource: " + path);
        return;
      }
      final byte[] data = in.readAllBytes();
      exchange.getResponseHeaders().set("Content-Type", contentTypeFor(path));
      exchange.sendResponseHeaders(200, data.length);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write(data);
      }
    }
  }

  // -------------------------------------------------------------- helpers

  private static boolean isValidSlotText(String text, Pattern slotPattern) {
    return text.isBlank() || slotPattern.matcher(text.trim()).matches();
  }

  private static boolean requireMethod(HttpExchange exchange, String method) throws IOException {
    if (!method.equalsIgnoreCase(exchange.getRequestMethod())) {
      sendError(exchange, 405, "method_not_allowed", "expected " + method);
      return false;
    }
    return true;
  }

  /** Bodies larger than this are rejected with 413 rather than trusting Content-Length. */
  private static final int MAX_BODY_BYTES = 64 * 1024;

  /**
   * Reads and parses the request body, capped at {@link #MAX_BODY_BYTES}. If the body is
   * too large, sends a 413 response itself and returns {@code null} — callers must check
   * for {@code null} and return without sending a further response.
   */
  private static Map<String, Object> readJsonBody(HttpExchange exchange) throws IOException {
    final byte[] raw = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
    if (raw.length > MAX_BODY_BYTES) {
      sendError(exchange, 413, "payload_too_large", "request body exceeds " + MAX_BODY_BYTES + " bytes");
      return null;
    }
    final String text = new String(raw, StandardCharsets.UTF_8);
    try {
      return Json.parseObject(text);
    } catch (RuntimeException e) {
      return Map.of();
    }
  }

  private static void sendJson(HttpExchange exchange, int status, Object value) throws IOException {
    sendRawJson(exchange, status, Json.write(value));
  }

  private static void sendRawJson(HttpExchange exchange, int status, String json) throws IOException {
    final byte[] data = json.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    exchange.sendResponseHeaders(status, data.length);
    try (OutputStream os = exchange.getResponseBody()) {
      os.write(data);
    }
  }

  private static void sendError(HttpExchange exchange, int status, String code, String message)
      throws IOException {
    sendJson(exchange, status, Json.obj("error", code, "message", message));
  }

  private static String contentTypeFor(String path) {
    final int dot = path.lastIndexOf('.');
    final String ext = dot < 0 ? "" : path.substring(dot + 1).toLowerCase();
    return switch (ext) {
      case "html" -> "text/html; charset=utf-8";
      case "js" -> "text/javascript; charset=utf-8";
      case "css" -> "text/css; charset=utf-8";
      case "json" -> "application/json; charset=utf-8";
      case "svg" -> "image/svg+xml";
      case "png" -> "image/png";
      case "ico" -> "image/x-icon";
      default -> "application/octet-stream";
    };
  }
}
