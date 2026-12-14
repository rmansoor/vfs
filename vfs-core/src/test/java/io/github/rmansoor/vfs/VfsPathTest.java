package io.github.rmansoor.vfs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The path rules. Every refused path is checked for <em>its own reason</em>, not only for being refused, so removing
 * one rule fails a test even when another rule would still catch the same path.
 *
 * <p>The cases come from CWBA-376 / data-access CloudPathsTest ("CWBA-376" below), from CWDI-232 / Studio Pipelines
 * FileBrowserTest.badPaths and its folder-name cases ("CWDI-232"), and from the rules of the library itself.</p>
 */
class VfsPathTest {

  // Fragments of the reasons, one per rule.
  static final String NULL = "is missing";
  static final String LENGTH = "longer than 1024";
  static final String ABSOLUTE = "not absolute";
  static final String CONTROL = "control character";
  static final String FORMAT = "invisible formatting";
  static final String SURROGATE = "unpaired surrogate";
  static final String EMPTY = "empty name";
  static final String DOT = "'.' name";
  static final String DOTDOT = "'..' name";
  static final String TILDE = "starts with ~";
  static final String SPACE = "starts or ends with a space";

  static String forbidden(char c) {
    return "contains '" + c + "'";
  }

  // ------------------------------------------------------------------------------------------ accepted paths

  @ParameterizedTest
  @ValueSource(strings = {
    "", "exports", "exports/sales", "exports/sales/", "2026 Q4/files-v1.2_final",               // CWBA-376
    "incoming", "archive/2026", "orders.csv", "Zeta.csv", "f00000.txt", "archive/2026/",         // CWDI-232
    "Zürich/日本語/файл.csv", "emoji😀/x", "a b/c d", "a  b", ".hidden", "...", "a..b", "..a", "a..", "a.b.c",
    "a~b", "a&b", "a=b", "a;b", "a,b", "a'b", "a[1]", "a{b}", "(x)", "a+b", "a!b", "a^b", "a`b", "NUL", "COM1",
    "\uFF0E\uFF0E/x" // full-width dots are ordinary characters: no file system treats them as ".."
  })
  void aPlainRelativePathIsAccepted(String path) throws Exception {
    assertNull(VfsPath.problem(path), path);
    VfsPath p = VfsPath.of(path);
    assertEquals(path.endsWith("/") ? path.substring(0, path.length() - 1) : path, p.toString());
  }

  @Test
  void theEmptyPathIsTheRoot() throws Exception {
    assertSame(VfsPath.ROOT, VfsPath.of(""));
    assertTrue(VfsPath.ROOT.isRoot());
    assertEquals("", VfsPath.ROOT.toString());
    assertEquals(List.of(), VfsPath.ROOT.segments());
    assertEquals("", VfsPath.ROOT.name());
  }

  @Test
  void aTrailingSlashIsTheSpellingOfAFolderAndIsDropped() throws Exception {
    assertEquals(VfsPath.of("a/b"), VfsPath.of("a/b/"));
    assertEquals("a/b", VfsPath.of("a/b/").toString());
    assertEquals(VfsPath.of("a/b").hashCode(), VfsPath.of("a/b/").hashCode());
  }

  // ------------------------------------------------------------------------------------------ refused paths

  static Stream<Arguments> refused() {
    List<Arguments> out = new ArrayList<>();
    // not there at all
    out.add(Arguments.of(null, NULL));
    // absolute paths and the home directory
    for (String p : new String[] {"/", "/etc", "/etc/passwd", "//x", "///", "/exports", "/ ", "//"}) {
      out.add(Arguments.of(p, ABSOLUTE));                                                     // CWBA-376, CWDI-232
    }
    // "." and ".." names, wherever they stand
    for (String p : new String[] {"..", "../private", "archive/../..", "archive/../../private", "../other-bucket",
      "exports/../../x", "a/..", "a/../b", "a/b/../c", "../"}) {
      out.add(Arguments.of(p, DOTDOT));                                                       // CWBA-376, CWDI-232
    }
    for (String p : new String[] {".", "./", "./archive", "./exports", "archive/./2026", "a/.", "a/./b"}) {
      out.add(Arguments.of(p, DOT));                                                          // CWBA-376, CWDI-232
    }
    // empty names
    for (String p : new String[] {"archive//2026", "a//b", "a///b", "a//", "a/b//"}) {
      out.add(Arguments.of(p, EMPTY));                                                        // CWBA-376, CWDI-232
    }
    // a name that starts with ~
    for (String p : new String[] {"~", "~root", "~/x", "archive/~root", "a/b/~", "~user/.ssh"}) {
      out.add(Arguments.of(p, TILDE));                                                        // CWDI-232
    }
    // spaces at the edge of a name
    for (String p : new String[] {" a", "a ", "a /b", "a/ b", "a/b ", " ", "a/ ", "a\u00a0", "\u00a0a", "a\u3000/b", "\u2003a"}) {
      out.add(Arguments.of(p, SPACE));                                                        // CWBA-376, unicode spaces
    }
    // encodings: "%" is refused whole, so %2e%2e never reaches a layer that decodes
    for (String p : new String[] {"%2e%2e", "%2E%2E%2Fx", "%2e%2e/x", "%2e%2e/private", "%252e%252e/private", "..%2fprivate",
      "archive%2f..%2f..", "%c0%ae%c0%ae/x", "a%00b", "%", "100%", ".%2e", "%2e."}) {
      out.add(Arguments.of(p, forbidden('%')));
    }
    // variables
    for (String p : new String[] {"$HOME", "${INCOMING}", "archive/${X}", "${user.home}", "a$b", "$"}) {
      out.add(Arguments.of(p, forbidden('$')));                                               // CWBA-376, CWDI-232
    }
    // backslashes
    for (String p : new String[] {"a\\..\\b", "archive\\2026", "\\\\server\\share", "a\\b"}) {
      out.add(Arguments.of(p, forbidden('\\')));                                              // CWBA-376, CWDI-232
    }
    // schemes, drive letters, credentials
    for (String p : new String[] {"C:/Windows", "C:\\Windows", "file:///etc", "s3://other/x", "user:pass@host", "a:b", ":"}) {
      out.add(Arguments.of(p, forbidden(':')));                                               // CWBA-376, CWDI-232
    }
    out.add(Arguments.of("a@b", forbidden('@')));
    out.add(Arguments.of("user@host/x", forbidden('@')));
    // query, fragment and wildcards
    out.add(Arguments.of("a?b", forbidden('?')));                                             // CWBA-376, CWDI-232
    out.add(Arguments.of("a#b", forbidden('#')));                                             // CWBA-376
    out.add(Arguments.of("a*", forbidden('*')));                                              // CWDI-232
    out.add(Arguments.of("a\"b", forbidden('"')));
    out.add(Arguments.of("a<b", forbidden('<')));
    out.add(Arguments.of("a>b", forbidden('>')));
    out.add(Arguments.of("a|b", forbidden('|')));
    // control characters
    for (String p : new String[] {"arch\u0000ive", "arch\nive", "a\u0000b", "a\nb", "a\rb", "a\tb", "\u0000", "a/\u001f", "\u007f",
      "a\u0085b", "a\u009fb", "x\u001b[2J"}) {
      out.add(Arguments.of(p, CONTROL));                                                      // CWBA-376, CWDI-232
    }
    // invisible and direction-changing characters
    for (String p : new String[] {"a\u202eb", "a\u200bb", "\ufeffa", "a\u2028b", "a\u2029b", "a\u200fb", "a\u2066b", "a\u00adb"}) {
      out.add(Arguments.of(p, FORMAT));
    }
    // unpaired surrogates
    for (String p : new String[] {"a\ud800b", "a\udc00b", "\ud83d", "a\ude00", "\ud83d\ud83d\ude00"}) {
      out.add(Arguments.of(p, SURROGATE));
    }
    // length
    out.add(Arguments.of("a".repeat(1025), LENGTH));
    out.add(Arguments.of("a/".repeat(600), LENGTH));                                          // CWDI-232 aVeryLongPathIsRefused
    out.add(Arguments.of("%".repeat(1025), LENGTH));
    out.add(Arguments.of("/".repeat(2000), LENGTH));
    return out.stream();
  }

  @ParameterizedTest
  @MethodSource("refused")
  void aPathThatBreaksARuleIsRefusedForThatRule(String path, String reason) {
    String problem = VfsPath.problem(path);
    assertNotNull(problem, "should be refused: " + path);
    assertTrue(problem.contains(reason), "reason for " + path + " was '" + problem + "', expected it to contain '" + reason + "'");
    VfsException.InvalidPath e = assertThrows(VfsException.InvalidPath.class, () -> VfsPath.of(path));
    assertTrue(e.getMessage().startsWith("The path ") && e.getMessage().contains(reason), e.getMessage());
  }

  @Test
  void aReasonNeverContainsThePath() {
    String path = "secret-looking-name/..";
    String problem = VfsPath.problem(path);
    assertNotNull(problem);
    assertFalse(problem.contains("secret-looking-name"));
    assertFalse(VfsPath.problem("a\u0000b").contains("\u0000"));
  }

  @Test
  void everyControlCharacterIsRefusedAnywhereInAPath() {
    List<Integer> controls = new ArrayList<>();
    for (int c = 0; c <= 0x1f; c++) {
      controls.add(c);
    }
    for (int c = 0x7f; c <= 0x9f; c++) {
      controls.add(c);
    }
    assertEquals(65, controls.size());
    for (int c : controls) {
      String ch = String.valueOf((char) c);
      for (String path : new String[] {"a" + ch + "b", ch + "a", "a" + ch, "a/" + ch + "/b", ch}) {
        String problem = VfsPath.problem(path);
        assertNotNull(problem, "U+" + Integer.toHexString(c) + " in " + path.length() + " chars");
        assertTrue(problem.contains(CONTROL), "U+" + Integer.toHexString(c) + ": " + problem);
      }
    }
  }

  /** Pins the whole printable ASCII range: exactly the documented characters are refused, at the start, middle and end. */
  @Test
  void exactlyTheDocumentedAsciiCharactersAreRefused() {
    String refusedChars = "\\%?#@:$*\"<>|";
    for (char c = 0x20; c < 0x7f; c++) {
      if (c == '/') {
        continue;
      }
      String middle = "a" + c + "b";
      String problem = VfsPath.problem(middle);
      if (refusedChars.indexOf(c) >= 0) {
        assertNotNull(problem, "'" + c + "' should be refused");
        assertTrue(problem.contains(forbidden(c)), problem);
        assertNotNull(VfsPath.problem(c + "ab"), "'" + c + "' at the start");
        assertNotNull(VfsPath.problem("ab" + c), "'" + c + "' at the end");
      } else {
        assertNull(problem, "'" + c + "' in the middle of a name should be accepted: " + problem);
      }
    }
  }

  @Test
  void theLengthLimitIsExactlyTheDocumentedOne() throws Exception {
    assertEquals(1024, VfsPath.MAX_LENGTH);
    assertNull(VfsPath.problem("a".repeat(1024)));
    assertNull(VfsPath.problem("a/".repeat(512)));            // 1,024 characters with the trailing slash
    assertEquals(1024, VfsPath.of("a/".repeat(512)).toString().length() + 1);
    assertNotNull(VfsPath.problem("a/".repeat(512) + "a"));    // 1,025
    assertNotNull(VfsPath.problem("a".repeat(1025)));
  }

  // ------------------------------------------------------------------------------------------ names

  @Test
  void aNameIsOnePathNameWithoutSlashes() {
    assertNull(VfsPath.nameProblem("sales-2026-12-01.csv"));                                  // CWBA-376 nameProblem
    assertNull(VfsPath.nameProblem("a b.txt"));
    assertTrue(VfsPath.nameProblem("a/b.csv").contains("can't contain /"));                   // CWBA-376
    assertTrue(VfsPath.nameProblem("a/").contains("can't contain /"));
    assertTrue(VfsPath.nameProblem("/a").contains("can't contain /"));
    assertTrue(VfsPath.nameProblem("").contains(NULL));                                       // CWBA-376
    assertTrue(VfsPath.nameProblem(null).contains(NULL));
    for (String bad : List.of("..", ".", "~x", "$X", " x", "x ", "a\\b", "a:b", "%2e%2e")) {  // CWDI-232 newFolder names
      assertNotNull(VfsPath.nameProblem(bad), bad);
    }
    assertTrue(VfsPath.nameProblem("..").contains(DOTDOT));
    assertTrue(VfsPath.nameProblem("%2e%2e").contains(forbidden('%')));
  }

  // ------------------------------------------------------------------------------------------ operations

  @Test
  void aPathHasNamesAParentAndAChild() throws Exception {
    VfsPath p = VfsPath.of("a/b/c.txt");
    assertEquals(List.of("a", "b", "c.txt"), p.segments());
    assertEquals("c.txt", p.name());
    assertEquals(Optional.of(VfsPath.of("a/b")), p.parent());
    assertEquals(Optional.of(VfsPath.ROOT), VfsPath.of("a").parent());
    assertEquals(Optional.empty(), VfsPath.ROOT.parent());
    assertEquals(VfsPath.of("a"), VfsPath.ROOT.child("a"));
    assertEquals(VfsPath.of("a/b"), VfsPath.of("a").child("b"));
    assertThrows(UnsupportedOperationException.class, () -> p.segments().add("x"));
    for (String bad : List.of("..", ".", "a/b", "", "~", "x\u0000")) {
      assertThrows(VfsException.InvalidPath.class, () -> VfsPath.of("a").child(bad), bad);
    }
    assertThrows(VfsException.InvalidPath.class, () -> VfsPath.of("a").child(null));
    assertThrows(VfsException.InvalidPath.class, () -> VfsPath.of("a".repeat(1020)).child("bbbbbb"));
  }

  @Test
  void resolveJoinsAndStaysWithinTheLengthLimit() throws Exception {
    assertEquals(VfsPath.of("p/q/r"), VfsPath.of("p/q").resolve(VfsPath.of("r")));
    assertEquals(VfsPath.of("p"), VfsPath.of("p").resolve(VfsPath.ROOT));
    assertEquals(VfsPath.of("p"), VfsPath.ROOT.resolve(VfsPath.of("p")));
    assertEquals(VfsPath.ROOT, VfsPath.ROOT.resolve(VfsPath.ROOT));
    assertThrows(VfsException.InvalidPath.class, () -> VfsPath.of("a".repeat(600)).resolve(VfsPath.of("b".repeat(600))));
  }

  @Test
  void startsWithAndRelativeToCompareWholeNames() throws Exception {
    assertTrue(VfsPath.of("p/q/r").startsWith(VfsPath.of("p")));
    assertTrue(VfsPath.of("p/q/r").startsWith(VfsPath.of("p/q/r")));
    assertTrue(VfsPath.of("p").startsWith(VfsPath.ROOT));
    assertFalse(VfsPath.of("ab").startsWith(VfsPath.of("a")));
    assertFalse(VfsPath.of("ab/c").startsWith(VfsPath.of("a")));
    assertFalse(VfsPath.of("p").startsWith(VfsPath.of("p/q")));
    assertEquals(VfsPath.of("q/r"), VfsPath.of("p/q/r").relativeTo(VfsPath.of("p")));
    assertEquals(VfsPath.of("p/q"), VfsPath.of("p/q").relativeTo(VfsPath.ROOT));
    assertEquals(VfsPath.ROOT, VfsPath.of("p/q").relativeTo(VfsPath.of("p/q")));
    assertThrows(IllegalArgumentException.class, () -> VfsPath.of("ab/c").relativeTo(VfsPath.of("a")));
  }

  @Test
  void pathsAreComparedByTheirNamesOneAtATime() throws Exception {
    List<VfsPath> sorted = Stream.of("a-b", "a/b", "a", "b", "", "a/a").map(s -> {
      try {
        return VfsPath.of(s);
      } catch (VfsException e) {
        throw new IllegalStateException(e);
      }
    }).sorted().toList();
    assertEquals(List.of("", "a", "a/a", "a/b", "a-b", "b"), sorted.stream().map(VfsPath::toString).toList());
    assertNotEquals(VfsPath.of("a"), VfsPath.of("b"));
    assertNotEquals(VfsPath.of("a"), "a");
  }

  // ------------------------------------------------------------------------------------------ confinement

  /**
   * Whatever the string, a path that is accepted cannot leave the root, whether it is joined to a folder, decoded as
   * a URL, or read as a variable. A fixed seed makes the 300,000 strings the same every run.
   */
  @Test
  void noAcceptedPathCanLeaveTheRootByAnyReading() {
    String[] pieces = {"a", "b", "..", ".", "/", "//", "%", "%2e", "2e", "%2f", "\\", "~", "$", "{", "}", ":", "@", " ", "\u0000", "é",
      "\u202e", "x.y", "...", "*", "?", "#", "\ud83d", "\ude00", "😀"};
    Random random = new Random(42);
    Path base = Path.of("/data/root").toAbsolutePath().normalize();
    int accepted = 0;
    for (int i = 0; i < 300_000; i++) {
      StringBuilder sb = new StringBuilder();
      for (int k = random.nextInt(8) + 1; k > 0; k--) {
        sb.append(pieces[random.nextInt(pieces.length)]);
      }
      String s = sb.toString();
      if (VfsPath.problem(s) != null) {
        assertThrows(VfsException.InvalidPath.class, () -> VfsPath.of(s));
        continue;
      }
      accepted++;
      String text;
      try {
        text = VfsPath.of(s).toString();
      } catch (VfsException e) {
        throw new AssertionError(s, e);
      }
      Path resolved = base.resolve(text).normalize();
      assertTrue(resolved.startsWith(base), "joined path leaves the root: " + s);
      assertEquals(text, URLDecoder.decode(text.replace("+", "%2B"), StandardCharsets.UTF_8), "a decoder would change " + s);
      assertFalse(text.contains("${") || text.contains("\\") || text.startsWith("/") || text.startsWith("~"), s);
      for (String name : text.split("/", -1)) {
        assertFalse(name.isEmpty() || name.equals(".") || name.equals(".."), s);
      }
    }
    assertTrue(accepted > 1000, "the generator should produce many valid paths, got " + accepted);
  }
}
