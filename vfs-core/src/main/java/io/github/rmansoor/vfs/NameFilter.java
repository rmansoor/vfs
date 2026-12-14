package io.github.rmansoor.vfs;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;

/**
 * The name filter of {@link VfsClient#list}: one definition of wildcards, so every provider matches the same names.
 *
 * <p>A filter is one or more patterns separated by {@code ;}, for example {@code *.csv;*.txt}. In a pattern,
 * {@code *} matches any run of characters (including none) and {@code ?} matches exactly one character; every other
 * character stands for itself. Matching ignores case and applies to the entry's name alone, never to its folders.
 * A {@code null} or blank filter matches every name. Matching takes time proportional to the product of the name's
 * and the pattern's lengths, whatever the pattern, so a filter from a user cannot slow a server down.</p>
 */
public final class NameFilter implements Predicate<String> {

  /** The longest filter text accepted, in characters. */
  public static final int MAX_LENGTH = 256;

  /** A filter that matches every name. */
  public static final NameFilter ALL = new NameFilter(List.of());

  private final List<String> patterns;

  private NameFilter(List<String> patterns) {
    this.patterns = patterns;
  }

  /**
   * Parses a filter.
   *
   * @param glob the filter text, or {@code null} for all names
   * @return the filter
   * @throws IllegalArgumentException when the text is longer than {@value #MAX_LENGTH} characters
   */
  public static NameFilter of(String glob) {
    if (glob == null || glob.isBlank()) {
      return ALL;
    }
    if (glob.length() > MAX_LENGTH) {
      throw new IllegalArgumentException("A name filter has at most " + MAX_LENGTH + " characters.");
    }
    List<String> out = new ArrayList<>();
    for (String p : glob.split(";")) {
      String trimmed = p.strip();
      if (!trimmed.isEmpty()) {
        out.add(trimmed.toLowerCase(Locale.ROOT));
      }
    }
    return out.isEmpty() ? ALL : new NameFilter(List.copyOf(out));
  }

  /**
   * Whether a name passes the filter.
   *
   * @param name an entry's name
   * @return true when any pattern matches the whole name
   */
  @Override
  public boolean test(String name) {
    if (patterns.isEmpty()) {
      return true;
    }
    String n = name.toLowerCase(Locale.ROOT);
    for (String p : patterns) {
      if (matches(p, n)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Whether this filter lets every name through.
   *
   * @return true for {@link #ALL}
   */
  public boolean matchesAll() {
    return patterns.isEmpty();
  }

  /** Wildcard matching with one remembered star position, so it never backtracks more than once per star. */
  private static boolean matches(String pattern, String name) {
    int p = 0;
    int n = 0;
    int star = -1;
    int mark = 0;
    while (n < name.length()) {
      if (p < pattern.length() && pattern.charAt(p) == '*') {
        star = p++;
        mark = n;
      } else if (p < pattern.length() && (pattern.charAt(p) == '?' || pattern.charAt(p) == name.charAt(n))) {
        p++;
        n++;
      } else if (star >= 0) {
        p = star + 1;
        n = ++mark;
      } else {
        return false;
      }
    }
    while (p < pattern.length() && pattern.charAt(p) == '*') {
      p++;
    }
    return p == pattern.length();
  }

  @Override
  public String toString() {
    return patterns.isEmpty() ? "*" : String.join(";", patterns);
  }
}
