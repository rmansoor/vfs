package io.github.rmansoor.vfs.testkit;

import java.util.List;

/** Paths that every provider's clients must never see ({@link #REFUSED}) and names they must handle ({@link #NAMES}). */
public final class PathCorpus {

  private PathCorpus() {
  }

  /**
   * Text that is not a path: {@code VfsPath.of} refuses each, so no provider and no client ever gets one. The
   * commons-vfs2 adapter's tests feed them through URIs, in plain and percent-encoded form.
   */
  public static final List<String> REFUSED = List.of(
      "..", "../x", "a/..", "a/../b", "a/../../b", "./a", "a/./b", ".",
      "/", "/etc/passwd", "//host/share", "a//b",
      "a\\b", "..\\x", "C:\\Windows", "C:/x", "file:///etc/passwd", "http://host/x", "user:pass@host/x", "me@example", "@",
      "%2e%2e/x", "a/%2e%2e/b", "%252e%252e/x", "a%2fb", "100%",
      "${HOME}/x", "a/${var}", "$HOME", "a$b",
      "~", "~root/x", "a/~b",
      "a\u0000b", "a\nb", "a\rb", "a\tb", "a\u007fb", "a\u0085b", "\u001b[31mred",
      "a?b", "a#b", "a*b", "a<b", "a>b", "a|b", "a\"b",
      " lead", "trail ", "a/ b", "a /b",
      "a\u202eb", "a\u200bb", "a\ufeffb", "a\ud800b",
      "x".repeat(1025));

  /** Names that are valid and that stores handle differently enough to need a test. */
  public static final List<String> NAMES = List.of(
      "plain.txt", "with space.txt", "größe.txt", "日本語.txt", "emoji-\uD83D\uDE00.txt", "dir with space/inner name.txt",
      "ünïcödé/ünder földer/ファイル.txt", "a.b.c", ".hidden", "-dash", "...", "a..", "..a", "UPPER.TXT", "semi;colon.txt",
      "comma,name.txt", "quote'name.txt", "paren(1).txt", "plus+name.txt", "equals=name.txt", "amp&name.txt",
      "bracket[1].txt", "brace{1}.txt", "caret^name.txt", "back`tick.txt", "bang!name.txt");
}
