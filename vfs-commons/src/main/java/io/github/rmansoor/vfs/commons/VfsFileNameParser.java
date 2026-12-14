package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.VfsPath;
import java.util.Optional;
import org.apache.commons.vfs2.FileName;
import org.apache.commons.vfs2.FileSystemException;
import org.apache.commons.vfs2.FileType;
import org.apache.commons.vfs2.provider.AbstractFileNameParser;
import org.apache.commons.vfs2.provider.UriParser;
import org.apache.commons.vfs2.provider.VfsComponentContext;

/**
 * Reads {@code vfsc://<connection>/<path>}. The connection name is percent-encoded. The path is checked with
 * {@link VfsPath}, so a URI that cannot name a file inside the connection is refused here, before any file object
 * exists. Error messages never repeat the URI, because a URI might carry something that looks like a password.
 */
final class VfsFileNameParser extends AbstractFileNameParser {

  /** Characters that must not appear unencoded in the authority: they would make it a user, a port or a query. */
  private static final String NOT_IN_AUTHORITY = "@:?#\\";

  @Override
  public FileName parseUri(VfsComponentContext context, FileName base, String uri) throws FileSystemException {
    StringBuilder rest = new StringBuilder();
    String scheme = UriParser.extractScheme(context.getFileSystemManager().getSchemes(), uri, rest);
    if (!VfsUris.SCHEME.equals(scheme)) {
      throw new VfsFileSystemException(VfsFileSystemException.Kind.INVALID_PATH, "Not a " + VfsUris.SCHEME + " URI.");
    }
    if (rest.length() < 2 || rest.charAt(0) != '/' || rest.charAt(1) != '/') {
      throw new VfsFileSystemException(VfsFileSystemException.Kind.INVALID_PATH,
          "A " + VfsUris.SCHEME + " URI is " + VfsUris.SCHEME + "://<connection>/<path>.");
    }
    rest.delete(0, 2);
    int slash = rest.indexOf("/");
    String authority = slash < 0 ? rest.toString() : rest.substring(0, slash);
    rest.delete(0, slash < 0 ? rest.length() : slash);
    if (authority.isEmpty()) {
      throw new VfsFileSystemException(VfsFileSystemException.Kind.INVALID_PATH, "The URI has no connection name.");
    }
    for (int i = 0; i < authority.length(); i++) {
      if (NOT_IN_AUTHORITY.indexOf(authority.charAt(i)) >= 0) {
        throw new VfsFileSystemException(VfsFileSystemException.Kind.INVALID_PATH,
            "The connection name of a " + VfsUris.SCHEME + " URI takes no user, password, port or query; "
                + "write @ : ? # and \\ in a name as %XX.");
      }
    }
    String connection = decodeEscapes(authority, true);
    if (connection == null) {
      throw new VfsFileSystemException(VfsFileSystemException.Kind.INVALID_PATH, "The connection name of the URI has a bad %-escape.");
    }
    String problem = connectionProblem(connection);
    if (problem != null) {
      throw new VfsFileSystemException(VfsFileSystemException.Kind.INVALID_PATH, "The connection name " + problem + ".");
    }

    FileType type = FileType.FOLDER;
    if (rest.length() == 0) {
      rest.append('/');
    } else {
      // commons-vfs2 decodes %XX one byte at a time, which garbles UTF-8; so the escapes of non-ASCII characters are
      // decoded here, and the ASCII ones are left to commons-vfs2 (once).
      String decoded = decodeEscapes(rest.toString(), false);
      if (decoded == null) {
        throw new VfsFileSystemException(VfsFileSystemException.Kind.INVALID_PATH, "The path of the URI has a bad %-escape.");
      }
      rest.setLength(0);
      rest.append(decoded);
      try {
        UriParser.canonicalizePath(rest, 0, rest.length(), this);
        type = UriParser.normalisePath(rest);
      } catch (FileSystemException e) {
        // commons-vfs2's own messages repeat the path; ours say what is wrong.
        String code = String.valueOf(e.getCode());
        throw new VfsFileSystemException(VfsFileSystemException.Kind.INVALID_PATH,
            code.contains("invalid-relative-path") ? "The path of the URI leaves the root of the connection." : "The path of the URI is not valid (a bad %-escape).");
      }
    }
    String path = rest.toString();
    checkPath(path);
    return new VfsFileName(connection, path, type);
  }

  /**
   * Decodes {@code %XX} escapes as UTF-8.
   *
   * @param all whether to decode every escape (the connection name), or only those of non-ASCII bytes (the path, whose
   *            ASCII escapes commons-vfs2 decodes)
   * @return the decoded text, or {@code null} for an escape that is incomplete or is not valid UTF-8
   */
  static String decodeEscapes(String text, boolean all) {
    StringBuilder out = new StringBuilder(text.length());
    java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
    int i = 0;
    while (i < text.length()) {
      char c = text.charAt(i);
      int value = c == '%' ? escapeAt(text, i) : -1;
      if (value >= 0 && (all || value >= 0x80)) {
        bytes.write(value);
        i += 3;
        continue;
      }
      if (!flush(bytes, out) || (all && c == '%')) {
        return null;
      }
      out.append(c);
      i++;
    }
    return flush(bytes, out) ? out.toString() : null;
  }

  private static boolean flush(java.io.ByteArrayOutputStream bytes, StringBuilder out) {
    if (bytes.size() == 0) {
      return true;
    }
    try {
      out.append(java.nio.charset.StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
          .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
          .decode(java.nio.ByteBuffer.wrap(bytes.toByteArray())));
      bytes.reset();
      return true;
    } catch (java.nio.charset.CharacterCodingException e) {
      return false;
    }
  }

  /** The value of the escape {@code %XX} that starts at {@code percent}, or -1 when it is not a complete escape. */
  private static int escapeAt(String text, int percent) {
    if (percent + 2 >= text.length()) {
      return -1;
    }
    int hi = Character.digit(text.charAt(percent + 1), 16);
    int lo = Character.digit(text.charAt(percent + 2), 16);
    return hi < 0 || lo < 0 ? -1 : hi * 16 + lo;
  }

  /** Why a connection name is not usable, or {@code null}. */
  static String connectionProblem(String name) {
    if (name.isBlank()) {
      return "is empty";
    }
    if (name.length() > 200) {
      return "is longer than 200 characters";
    }
    if (name.chars().anyMatch(Character::isISOControl)) {
      return "has a control character";
    }
    return null;
  }

  /**
   * Converts the absolute path of a file name ({@code /a/b}) to a {@link VfsPath} ({@code a/b}).
   *
   * @throws FileSystemException {@code INVALID_PATH} when the path breaks a {@link VfsPath} rule
   */
  static VfsPath toVfsPath(String absolutePath) throws FileSystemException {
    String relative = absolutePath.startsWith("/") ? absolutePath.substring(1) : absolutePath;
    try {
      return VfsPath.of(relative);
    } catch (io.github.rmansoor.vfs.VfsException.InvalidPath e) {
      throw new VfsFileSystemException(VfsFileSystemException.Kind.INVALID_PATH, e.getMessage());
    }
  }

  private static void checkPath(String absolutePath) throws FileSystemException {
    toVfsPath(absolutePath);
  }

  /** The path for a name, or empty when the name is not a connection file name. */
  static Optional<String> connectionOf(FileName name) {
    return name instanceof VfsFileName v ? Optional.of(v.connection()) : Optional.empty();
  }
}
