package io.github.rmansoor.vfs;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Removes secrets from text, so that an exception message, a log line or a screen never shows one. A provider makes
 * a scrubber from the secrets it was given and runs every message that comes from outside (a vendor SDK's exception,
 * a server's error body) through it before the message goes into a {@link VfsException}.
 *
 * <p>Every occurrence of a secret is replaced by {@value #MASK}. Besides the secret as given, the scrubber knows
 * the forms a secret takes when a client library echoes it: URL-encoded (both {@code %20} and {@code +} for a
 * space), Base64 (standard and URL-safe, with and without padding), JSON-escaped, and, for a secret of several lines
 * such as a key, each line of eight or more characters. Longer secrets are replaced first, so that one secret that
 * contains another leaves no part of itself behind. Matching is exact: case is significant.</p>
 *
 * <p>Any non-empty secret is scrubbed, however short, so a one-character secret garbles the messages it appears in.
 * That is the safe choice. A secret made of parts (a JSON key file with a private key inside) must be added part by
 * part with {@link #with}, because an SDK may print one part alone.</p>
 *
 * <p>A scrubber holds the secrets in memory. Make one for a call or a client, and let it go; never store it. Its
 * {@link #toString()} shows no secret.</p>
 */
public final class Scrubber {

  /** What replaces a secret. */
  public static final String MASK = "****";

  private static final int MAX_CAUSES = 8;

  /** A scrubber that knows no secret. */
  public static final Scrubber NONE = new Scrubber(List.of());

  private final List<String> needles;

  private Scrubber(List<String> needles) {
    this.needles = needles;
  }

  /**
   * A scrubber for the secrets of a connection.
   *
   * @param secrets the secret values by field name; {@code null} values and empty values are ignored
   * @return the scrubber
   */
  public static Scrubber of(Map<String, String> secrets) {
    return of(secrets.values());
  }

  /**
   * A scrubber for some secret values.
   *
   * @param values the secrets; {@code null} and empty ones are ignored
   * @return the scrubber
   */
  public static Scrubber of(Collection<String> values) {
    return NONE.with(values.toArray(new String[0]));
  }

  /**
   * A scrubber that also knows more secrets: the parts of a composite secret, or a token the provider obtained.
   *
   * @param more the further secrets; {@code null} and empty ones are ignored
   * @return a new scrubber; this one does not change
   */
  public Scrubber with(String... more) {
    Set<String> all = new LinkedHashSet<>(needles);
    for (String v : more) {
      if (v == null || v.isEmpty()) {
        continue;
      }
      all.add(v);
      all.add(v.strip());
      all.add(URLEncoder.encode(v, StandardCharsets.UTF_8));
      all.add(URLEncoder.encode(v, StandardCharsets.UTF_8).replace("+", "%20"));
      byte[] bytes = v.getBytes(StandardCharsets.UTF_8);
      all.add(Base64.getEncoder().encodeToString(bytes));
      all.add(Base64.getEncoder().withoutPadding().encodeToString(bytes));
      all.add(Base64.getUrlEncoder().encodeToString(bytes));
      all.add(Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
      String json = v.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t");
      if (!json.equals(v)) {
        all.add(json);
      }
      if (v.indexOf('\n') >= 0) {
        for (String line : v.split("\\R")) {
          if (line.strip().length() >= 8) {
            all.add(line.strip());
          }
        }
      }
    }
    all.remove("");
    List<String> sorted = new ArrayList<>(all);
    sorted.sort(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder()));
    return new Scrubber(List.copyOf(sorted));
  }

  /**
   * The text with every known secret replaced by {@value #MASK}.
   *
   * @param text the text, or {@code null}
   * @return the text without secrets; {@code null} for {@code null}
   */
  public String scrub(String text) {
    if (text == null) {
      return null;
    }
    String out = text;
    for (String needle : needles) {
      out = out.replace(needle, MASK);
    }
    return out;
  }

  /**
   * A one-line description of an error and the errors that caused it (the class name and message of each, up to
   * eight), with the secrets removed. It never includes a stack trace.
   *
   * @param error the error
   * @return the description
   */
  public String describe(Throwable error) {
    StringBuilder sb = new StringBuilder();
    Map<Throwable, Boolean> seen = new IdentityHashMap<>();
    Throwable t = error;
    for (int i = 0; t != null && seen.put(t, Boolean.TRUE) == null; i++) {
      if (i == MAX_CAUSES) {
        sb.append("; ...");
        break;
      }
      if (i > 0) {
        sb.append("; caused by ");
      }
      sb.append(t.getClass().getName());
      String message = t.getMessage();
      if (message != null && !message.isBlank()) {
        sb.append(": ").append(scrub(message.replaceAll("\\s+", " ")));
      }
      t = t.getCause();
    }
    return sb.toString();
  }

  /**
   * Turns an error from outside into a {@link VfsException} that is safe to show. The message is
   * {@link #describe(Throwable) the description} of the error, and the new exception gets the original's stack trace
   * but <em>not</em> the original as its cause, because a cause carries its own, unscrubbed message into logs.
   *
   * @param factory makes the exception from a message, for example {@code VfsException.Unavailable::new}
   * @param error   the error from the SDK or the store
   * @param <E>     the exception type
   * @return the new exception
   */
  public <E extends VfsException> E sanitize(Function<String, E> factory, Throwable error) {
    E out = factory.apply(describe(error));
    out.setStackTrace(error.getStackTrace());
    return out;
  }

  /**
   * Whether the scrubber knows any secret.
   *
   * @return true when it knows none
   */
  public boolean isEmpty() {
    return needles.isEmpty();
  }

  /**
   * A description that shows no secret.
   *
   * @return text such as {@code Scrubber[12 forms]}
   */
  @Override
  public String toString() {
    return "Scrubber[" + needles.size() + " forms]";
  }
}
