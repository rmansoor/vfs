package io.github.rmansoor.vfs.graph;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Just enough JSON for Microsoft Graph's answers and the few bodies the provider sends: objects become {@link Map}s,
 * arrays {@link List}s, numbers {@link Long} or {@link Double}. The module brings no JSON library (its only dependency is
 * {@code vfs-core}).
 */
final class Json {

  /** The deepest nesting accepted; Graph's answers are a few levels deep. */
  private static final int MAX_DEPTH = 64;

  private final String s;
  private int i;

  private Json(String s) {
    this.s = s;
  }

  /**
   * Parses a JSON object.
   *
   * @param text the text
   * @return the object
   * @throws IllegalArgumentException when the text is not a JSON object
   */
  @SuppressWarnings("unchecked")
  static Map<String, Object> object(String text) {
    Object v = parse(text);
    if (!(v instanceof Map)) {
      throw new IllegalArgumentException("not a JSON object");
    }
    return (Map<String, Object>) v;
  }

  /**
   * Parses a JSON value.
   *
   * @param text the text
   * @return the value
   * @throws IllegalArgumentException when the text is not JSON
   */
  static Object parse(String text) {
    if (text == null) {
      throw new IllegalArgumentException("no JSON");
    }
    Json p = new Json(text);
    p.space();
    Object v = p.value(0);
    p.space();
    if (p.i != text.length()) {
      throw new IllegalArgumentException("text after the JSON value");
    }
    return v;
  }

  /**
   * A JSON string literal.
   *
   * @param text the text
   * @return the literal, quotes included
   */
  static String quote(String text) {
    StringBuilder b = new StringBuilder(text.length() + 2).append('"');
    for (int k = 0; k < text.length(); k++) {
      char c = text.charAt(k);
      switch (c) {
        case '"' -> b.append("\\\"");
        case '\\' -> b.append("\\\\");
        case '\n' -> b.append("\\n");
        case '\r' -> b.append("\\r");
        case '\t' -> b.append("\\t");
        default -> {
          if (c < 0x20 || c == 0x2028 || c == 0x2029) {
            b.append(String.format("\\u%04x", (int) c));
          } else {
            b.append(c);
          }
        }
      }
    }
    return b.append('"').toString();
  }

  private IllegalArgumentException bad(String what) {
    return new IllegalArgumentException("not JSON: " + what + " at " + i);
  }

  private void space() {
    while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\n' || s.charAt(i) == '\r' || s.charAt(i) == '\t')) {
      i++;
    }
  }

  private Object value(int depth) {
    if (depth > MAX_DEPTH) {
      throw bad("too deep");
    }
    if (i >= s.length()) {
      throw bad("end of text");
    }
    char c = s.charAt(i);
    switch (c) {
      case '{' -> {
        return obj(depth);
      }
      case '[' -> {
        return array(depth);
      }
      case '"' -> {
        return string();
      }
      case 't' -> {
        return literal("true", Boolean.TRUE);
      }
      case 'f' -> {
        return literal("false", Boolean.FALSE);
      }
      case 'n' -> {
        return literal("null", null);
      }
      default -> {
        return number();
      }
    }
  }

  private Object literal(String word, Object v) {
    if (!s.startsWith(word, i)) {
      throw bad("a literal");
    }
    i += word.length();
    return v;
  }

  private Map<String, Object> obj(int depth) {
    Map<String, Object> out = new LinkedHashMap<>();
    i++;
    space();
    if (i < s.length() && s.charAt(i) == '}') {
      i++;
      return out;
    }
    while (true) {
      space();
      if (i >= s.length() || s.charAt(i) != '"') {
        throw bad("a name");
      }
      String k = string();
      space();
      if (i >= s.length() || s.charAt(i) != ':') {
        throw bad("':'");
      }
      i++;
      space();
      out.put(k, value(depth + 1));
      space();
      if (i < s.length() && s.charAt(i) == ',') {
        i++;
      } else if (i < s.length() && s.charAt(i) == '}') {
        i++;
        return out;
      } else {
        throw bad("',' or '}'");
      }
    }
  }

  private List<Object> array(int depth) {
    List<Object> out = new ArrayList<>();
    i++;
    space();
    if (i < s.length() && s.charAt(i) == ']') {
      i++;
      return out;
    }
    while (true) {
      space();
      out.add(value(depth + 1));
      space();
      if (i < s.length() && s.charAt(i) == ',') {
        i++;
      } else if (i < s.length() && s.charAt(i) == ']') {
        i++;
        return out;
      } else {
        throw bad("',' or ']'");
      }
    }
  }

  private String string() {
    StringBuilder b = new StringBuilder();
    i++;
    while (i < s.length()) {
      char c = s.charAt(i++);
      if (c == '"') {
        return b.toString();
      }
      if (c != '\\') {
        b.append(c);
        continue;
      }
      if (i >= s.length()) {
        break;
      }
      char e = s.charAt(i++);
      switch (e) {
        case '"', '\\', '/' -> b.append(e);
        case 'b' -> b.append('\b');
        case 'f' -> b.append('\f');
        case 'n' -> b.append('\n');
        case 'r' -> b.append('\r');
        case 't' -> b.append('\t');
        case 'u' -> {
          if (i + 4 > s.length()) {
            throw bad("a \\u escape");
          }
          try {
            b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
          } catch (NumberFormatException x) {
            throw bad("a \\u escape");
          }
          i += 4;
        }
        default -> throw bad("an escape");
      }
    }
    throw bad("an unterminated string");
  }

  private Object number() {
    int start = i;
    while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
      i++;
    }
    String n = s.substring(start, i);
    if (n.isEmpty()) {
      throw bad("a value");
    }
    try {
      if (n.indexOf('.') < 0 && n.indexOf('e') < 0 && n.indexOf('E') < 0) {
        return Long.parseLong(n);
      }
      return Double.parseDouble(n);
    } catch (NumberFormatException x) {
      throw bad("a number");
    }
  }
}
