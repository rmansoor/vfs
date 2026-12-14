package io.github.rmansoor.vfs.commons;

import io.github.rmansoor.vfs.VfsPath;
import org.apache.commons.vfs2.provider.UriParser;

/** Builds {@code vfsc://} URIs, and says which characters of a connection name are written in a URI as {@code %XX}. */
public final class VfsUris {

  /** The URI scheme, {@value}. */
  public static final String SCHEME = "vfsc";

  /** Characters that cannot stand in a connection name inside a URI, so they are encoded (along with {@code %}). */
  static final char[] RESERVED_IN_NAME = {'/', '?', '#', '@', ':', '\\', ' '};

  private VfsUris() {
  }

  /**
   * The URI of the root of a connection.
   *
   * @param connection the connection's name
   * @return {@code vfsc://<connection>/}
   */
  public static String root(String connection) {
    return SCHEME + "://" + encodeName(connection) + "/";
  }

  /**
   * The URI of a file or folder of a connection.
   *
   * @param connection the connection's name
   * @param path       the path below the connection's root
   * @return {@code vfsc://<connection>/<path>}
   */
  public static String of(String connection, VfsPath path) {
    return SCHEME + "://" + encodeName(connection) + "/" + path;
  }

  /**
   * Encodes a connection name for the authority part of a URI.
   *
   * @param connection the name
   * @return the name with {@code % / ? # @ : \} and spaces written as {@code %XX}
   */
  static String encodeName(String connection) {
    return UriParser.encode(connection, RESERVED_IN_NAME);
  }
}
