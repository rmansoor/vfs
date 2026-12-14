package io.github.rmansoor.vfs;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * A path below a connection's root: folder and file names with {@code /} between them. This is the only path type
 * in the API, so that every provider and every client applies one set of rules, and no path can leave the root.
 *
 * <p>The empty path, {@link #ROOT}, is the connection's root itself. A path is never absolute, so there is nothing
 * "above" the root to reach. Rules, each tested and each refused with an {@link VfsException.InvalidPath}:</p>
 * <ul>
 * <li>at most {@value #MAX_LENGTH} characters;</li>
 * <li>no leading {@code /} (absolute path) and no empty names ({@code a//b}); one trailing {@code /} is accepted
 * as the spelling of a folder and dropped;</li>
 * <li>no {@code .} or {@code ..} name, and no name that starts with {@code ~} (a home directory);</li>
 * <li>none of {@code \ % ? # @ : $ * " < > |}. The backslash is a separator on Windows and a path escape elsewhere;
 * {@code %} would allow an encoded {@code %2e%2e}, which a URL or VFS layer decodes after the check;
 * {@code $} would allow {@code ${variable}}, which PDI substitutes; {@code :} and {@code @} would allow a scheme, a
 * drive letter or {@code user:password@host}; {@code ?} and {@code #} start a query or fragment in a URL; the rest
 * are wildcards or illegal in common file systems;</li>
 * <li>no control character (including DEL and the C1 controls), no invisible or direction-changing format
 * character (such as U+202E), no line or paragraph separator, and no unpaired surrogate;</li>
 * <li>no name that starts or ends with a space.</li>
 * </ul>
 *
 * <p>The price of these rules is that an object whose name has one of the refused characters cannot be reached
 * through a connection. That is deliberate: a path that cannot escape matters more. Names are otherwise free, so
 * Unicode names and names with inner spaces work. There is no normalisation: {@code a/b} and {@code a/b/} are the
 * same path, and nothing else is changed.</p>
 *
 * <p>Instances are immutable, comparable and safe to share between threads.</p>
 */
public final class VfsPath implements Comparable<VfsPath> {

  /** The longest path accepted, in characters. */
  public static final int MAX_LENGTH = 1024;

  /** The characters no name may contain (see the class description for why each is there). */
  static final String FORBIDDEN = "\\%?#@:$*\"<>|";

  /** The connection's root: no names at all. */
  public static final VfsPath ROOT = new VfsPath(List.of(), "");

  private final List<String> segments;
  private final String text;

  private VfsPath(List<String> segments, String text) {
    this.segments = segments;
    this.text = text;
  }

  /**
   * Parses a path relative to a connection's root.
   *
   * @param path the path; {@code ""} is the root, and one trailing {@code /} is allowed
   * @return the path
   * @throws VfsException.InvalidPath when the path breaks a rule (the message says which)
   */
  public static VfsPath of(String path) throws VfsException.InvalidPath {
    String problem = problem(path);
    if (problem != null) {
      throw new VfsException.InvalidPath("The path " + problem + ".");
    }
    if (path.isEmpty()) {
      return ROOT;
    }
    String clean = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    return new VfsPath(List.copyOf(List.of(clean.split("/", -1))), clean);
  }

  /**
   * Why a path is refused, or {@code null} when {@link #of} would accept it. For hosts that want to check input
   * (for example a request parameter) without catching an exception. The text completes the sentence "The path ...".
   * It never contains the path itself, so it is safe to log.
   *
   * @param path the path to check
   * @return the reason, or {@code null} for a valid path
   */
  public static String problem(String path) {
    if (path == null) {                                                                       // rule:null
      return "is missing";
    }
    if (path.length() > MAX_LENGTH) {                                                         // rule:length
      return "is longer than " + MAX_LENGTH + " characters";
    }
    if (path.isEmpty()) {
      return null;
    }
    if (path.startsWith("/")) {                                                               // rule:absolute
      return "must be relative to the connection's root, not absolute (it starts with /)";
    }
    for (int i = 0; i < path.length(); i++) {
      char ch = path.charAt(i);
      if (Character.isISOControl(ch)) {                                                       // rule:control
        return "contains a control character";
      }
      int type = Character.getType(ch);
      if (type == Character.FORMAT || type == Character.LINE_SEPARATOR                        // rule:format
        || type == Character.PARAGRAPH_SEPARATOR) {
        return "contains an invisible formatting or separator character";
      }
      if (Character.isHighSurrogate(ch) && i + 1 < path.length() && Character.isLowSurrogate(path.charAt(i + 1))) {
        i++;
        continue;
      }
      if (Character.isSurrogate(ch)) {                                                        // rule:surrogate
        return "contains an unpaired surrogate character";
      }
      if (FORBIDDEN.indexOf(ch) >= 0) {                                                       // rule:forbidden
        return "contains '" + ch + "', which is not allowed in a path";
      }
    }
    String clean = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    for (String name : clean.split("/", -1)) {
      if (name.isEmpty()) {                                                                   // rule:empty-name
        return "contains an empty name (//)";
      }
      if (name.equals(".")) {                                                                 // rule:dot
        return "contains a '.' name";
      }
      if (name.equals("..")) {                                                                // rule:dotdot
        return "contains a '..' name";
      }
      if (name.startsWith("~")) {                                                             // rule:tilde
        return "has a name that starts with ~";
      }
      if (edgeSpace(name.charAt(0)) || edgeSpace(name.charAt(name.length() - 1))) {           // rule:space
        return "has a name that starts or ends with a space";
      }
    }
    return null;
  }

  /** A space at the edge of a name: Unicode space separators (U+0020, U+00A0, U+3000, ...). Tabs and the like are controls. */
  private static boolean edgeSpace(char ch) {
    return Character.isSpaceChar(ch);
  }

  /**
   * Why a string is not one valid file or folder name, or {@code null} when it is. A name is a path of one name:
   * the same rules, and no {@code /} at all.
   *
   * @param name the name to check
   * @return the reason, or {@code null} for a valid name
   */
  public static String nameProblem(String name) {
    if (name == null || name.isEmpty()) {                                                     // rule:name-missing
      return "is missing";
    }
    if (name.indexOf('/') >= 0) {                                                             // rule:name-slash
      return "is a name, so it can't contain /";
    }
    return problem(name);
  }

  /**
   * Whether this is the connection's root.
   *
   * @return true for {@link #ROOT}
   */
  public boolean isRoot() {
    return segments.isEmpty();
  }

  /**
   * The names from the root down; empty for the root.
   *
   * @return an unmodifiable list
   */
  public List<String> segments() {
    return segments;
  }

  /**
   * The last name: the file or folder's own name.
   *
   * @return the name, or {@code ""} for the root
   */
  public String name() {
    return segments.isEmpty() ? "" : segments.get(segments.size() - 1);
  }

  /**
   * The folder that holds this path.
   *
   * @return the parent, or empty for the root
   */
  public Optional<VfsPath> parent() {
    if (segments.isEmpty()) {
      return Optional.empty();
    }
    if (segments.size() == 1) {
      return Optional.of(ROOT);
    }
    List<String> up = segments.subList(0, segments.size() - 1);
    return Optional.of(new VfsPath(List.copyOf(up), text.substring(0, text.length() - name().length() - 1)));
  }

  /**
   * The path of a file or folder directly under this one.
   *
   * @param name one valid name (see {@link #nameProblem})
   * @return this path with the name added
   * @throws VfsException.InvalidPath when the name is not valid, or the result would be too long
   */
  public VfsPath child(String name) throws VfsException.InvalidPath {
    String problem = nameProblem(name);
    if (problem != null) {
      throw new VfsException.InvalidPath("The name " + problem + ".");
    }
    return of(text.isEmpty() ? name : text + "/" + name);
  }

  /**
   * This path followed by another one, for example a connection's prefix followed by a client's path.
   *
   * @param other the path below this one
   * @return the combined path
   * @throws VfsException.InvalidPath when the result would be longer than {@value #MAX_LENGTH} characters
   */
  public VfsPath resolve(VfsPath other) throws VfsException.InvalidPath {
    if (other.isRoot()) {
      return this;
    }
    if (isRoot()) {
      return other;
    }
    return of(text + "/" + other.text);
  }

  /**
   * Whether this path is {@code prefix} or lies below it, comparing whole names ({@code ab} is not below {@code a}).
   *
   * @param prefix the folder
   * @return true when this path is at or below {@code prefix}
   */
  public boolean startsWith(VfsPath prefix) {
    return segments.size() >= prefix.segments.size() && segments.subList(0, prefix.segments.size()).equals(prefix.segments);
  }

  /**
   * The part of this path below {@code prefix}: what a provider does with an object key it listed under the
   * connection's prefix.
   *
   * @param prefix a folder this path is at or below
   * @return the remaining path
   * @throws IllegalArgumentException when this path is not at or below {@code prefix}
   */
  public VfsPath relativeTo(VfsPath prefix) {
    if (!startsWith(prefix)) {
      throw new IllegalArgumentException("not below the prefix");
    }
    if (prefix.isRoot()) {
      return this;
    }
    List<String> rest = new ArrayList<>(segments.subList(prefix.segments.size(), segments.size()));
    return new VfsPath(Collections.unmodifiableList(rest), String.join("/", rest));
  }

  /**
   * The names joined by {@code /}, without a leading or trailing slash.
   *
   * @return the path text; {@code ""} for the root
   */
  @Override
  public String toString() {
    return text;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof VfsPath p && p.text.equals(text);
  }

  @Override
  public int hashCode() {
    return text.hashCode();
  }

  /** Orders by name, one name at a time, so a folder sorts together with everything below it. */
  @Override
  public int compareTo(VfsPath o) {
    int n = Math.min(segments.size(), o.segments.size());
    for (int i = 0; i < n; i++) {
      int c = segments.get(i).compareTo(o.segments.get(i));
      if (c != 0) {
        return c;
      }
    }
    return Integer.compare(segments.size(), o.segments.size());
  }
}
