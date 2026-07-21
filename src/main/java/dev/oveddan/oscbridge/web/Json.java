package dev.oveddan.oscbridge.web;

import java.util.List;
import java.util.Map;

/**
 * Minimal hand-rolled JSON writer. No third-party deps are packaged into the
 * .bwextension (the pom has no shade plugin), so this replaces a real JSON
 * library for the small set of shapes the web API needs to emit.
 *
 * Supports: {@link Map} (object, insertion order preserved by caller),
 * {@link List} (array), {@link String}, {@link Number}, {@link Boolean},
 * and {@code null}. Anything else is written via {@code String.valueOf}.
 */
public final class Json {

  private Json() {
  }

  public static String write(Object value) {
    final StringBuilder out = new StringBuilder();
    writeValue(out, value);
    return out.toString();
  }

  @SuppressWarnings("unchecked")
  private static void writeValue(StringBuilder out, Object value) {
    if (value == null) {
      out.append("null");
    } else if (value instanceof String s) {
      writeString(out, s);
    } else if (value instanceof Boolean b) {
      out.append(b.toString());
    } else if (value instanceof Number n) {
      writeNumber(out, n);
    } else if (value instanceof Map<?, ?> m) {
      writeObject(out, (Map<String, Object>) m);
    } else if (value instanceof List<?> l) {
      writeArray(out, l);
    } else {
      writeString(out, String.valueOf(value));
    }
  }

  private static void writeNumber(StringBuilder out, Number n) {
    if (n instanceof Double d) {
      if (d.isNaN() || d.isInfinite()) {
        out.append("null");
      } else if (d == Math.floor(d) && !d.isInfinite() && Math.abs(d) < 1e15) {
        out.append(String.valueOf(d.longValue()));
      } else {
        out.append(d.toString());
      }
    } else if (n instanceof Float f) {
      writeNumber(out, f.doubleValue());
    } else {
      out.append(n.toString());
    }
  }

  private static void writeObject(StringBuilder out, Map<String, Object> map) {
    out.append('{');
    boolean first = true;
    for (Map.Entry<String, Object> e : map.entrySet()) {
      if (!first) {
        out.append(',');
      }
      first = false;
      writeString(out, e.getKey());
      out.append(':');
      writeValue(out, e.getValue());
    }
    out.append('}');
  }

  private static void writeArray(StringBuilder out, List<?> list) {
    out.append('[');
    boolean first = true;
    for (Object item : list) {
      if (!first) {
        out.append(',');
      }
      first = false;
      writeValue(out, item);
    }
    out.append(']');
  }

  private static void writeString(StringBuilder out, String s) {
    out.append('"');
    for (int i = 0; i < s.length(); i++) {
      final char c = s.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        default -> {
          if (c < 0x20 || c == 0x7f) {
            out.append(String.format("\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    out.append('"');
  }

  public static Map<String, Object> obj(Object... kv) {
    if (kv.length % 2 != 0) {
      throw new IllegalArgumentException("obj() requires an even number of arguments");
    }
    final java.util.LinkedHashMap<String, Object> map = new java.util.LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      map.put(String.valueOf(kv[i]), kv[i + 1]);
    }
    return map;
  }

  /**
   * Extremely small, tolerant JSON object parser sufficient for reading the
   * flat request bodies this API accepts ({@code {"text":"..."}},
   * {@code {"coord":"...","oscAddress":"..."}}, {@code {"host":"...","port":1}})
   * and the status file emitted by chromatik-mcp. Not a general-purpose
   * parser: nested objects/arrays in values are not needed and not supported.
   */
  public static Map<String, Object> parseObject(String text) {
    final java.util.LinkedHashMap<String, Object> result = new java.util.LinkedHashMap<>();
    if (text == null) {
      return result;
    }
    final Parser p = new Parser(text);
    p.skipWhitespace();
    if (!p.consumeIf('{')) {
      return result;
    }
    p.skipWhitespace();
    if (p.consumeIf('}')) {
      return result;
    }
    while (true) {
      p.skipWhitespace();
      final String key = p.parseString();
      p.skipWhitespace();
      p.expect(':');
      p.skipWhitespace();
      final Object value = p.parseValue();
      result.put(key, value);
      p.skipWhitespace();
      if (p.consumeIf(',')) {
        continue;
      }
      p.consumeIf('}');
      break;
    }
    return result;
  }

  private static final class Parser {
    private final String s;
    private int i;

    Parser(String s) {
      this.s = s;
    }

    void skipWhitespace() {
      while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
        i++;
      }
    }

    boolean consumeIf(char c) {
      if (i < s.length() && s.charAt(i) == c) {
        i++;
        return true;
      }
      return false;
    }

    void expect(char c) {
      if (!consumeIf(c)) {
        throw new IllegalArgumentException("expected '" + c + "' at " + i);
      }
    }

    Object parseValue() {
      skipWhitespace();
      if (i >= s.length()) {
        throw new IllegalArgumentException("unexpected end of input");
      }
      final char c = s.charAt(i);
      if (c == '"') {
        return parseString();
      } else if (c == '{') {
        return parseObjectValue();
      } else if (c == '[') {
        return parseArrayValue();
      } else if (s.startsWith("true", i)) {
        i += 4;
        return Boolean.TRUE;
      } else if (s.startsWith("false", i)) {
        i += 5;
        return Boolean.FALSE;
      } else if (s.startsWith("null", i)) {
        i += 4;
        return null;
      } else {
        return parseNumber();
      }
    }

    Map<String, Object> parseObjectValue() {
      final java.util.LinkedHashMap<String, Object> map = new java.util.LinkedHashMap<>();
      expect('{');
      skipWhitespace();
      if (consumeIf('}')) {
        return map;
      }
      while (true) {
        skipWhitespace();
        final String key = parseString();
        skipWhitespace();
        expect(':');
        final Object value = parseValue();
        map.put(key, value);
        skipWhitespace();
        if (consumeIf(',')) {
          continue;
        }
        expect('}');
        break;
      }
      return map;
    }

    List<Object> parseArrayValue() {
      final java.util.ArrayList<Object> list = new java.util.ArrayList<>();
      expect('[');
      skipWhitespace();
      if (consumeIf(']')) {
        return list;
      }
      while (true) {
        list.add(parseValue());
        skipWhitespace();
        if (consumeIf(',')) {
          continue;
        }
        expect(']');
        break;
      }
      return list;
    }

    String parseString() {
      expect('"');
      final StringBuilder out = new StringBuilder();
      while (true) {
        if (i >= s.length()) {
          throw new IllegalArgumentException("unterminated string");
        }
        final char c = s.charAt(i++);
        if (c == '"') {
          break;
        }
        if (c == '\\') {
          final char esc = s.charAt(i++);
          switch (esc) {
            case '"' -> out.append('"');
            case '\\' -> out.append('\\');
            case '/' -> out.append('/');
            case 'n' -> out.append('\n');
            case 'r' -> out.append('\r');
            case 't' -> out.append('\t');
            case 'b' -> out.append('\b');
            case 'f' -> out.append('\f');
            case 'u' -> {
              final String hex = s.substring(i, i + 4);
              out.append((char) Integer.parseInt(hex, 16));
              i += 4;
            }
            default -> out.append(esc);
          }
        } else {
          out.append(c);
        }
      }
      return out.toString();
    }

    Number parseNumber() {
      final int start = i;
      while (i < s.length() && "-+.eE0123456789".indexOf(s.charAt(i)) >= 0) {
        i++;
      }
      final String num = s.substring(start, i);
      if (num.isEmpty()) {
        throw new IllegalArgumentException("expected number at " + start);
      }
      if (num.contains(".") || num.contains("e") || num.contains("E")) {
        return Double.parseDouble(num);
      }
      try {
        return Long.parseLong(num);
      } catch (NumberFormatException e) {
        return Double.parseDouble(num);
      }
    }
  }
}
