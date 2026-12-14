package io.github.rmansoor.vfs.commons;

import org.apache.commons.vfs2.FileName;
import org.apache.commons.vfs2.FileType;
import org.apache.commons.vfs2.provider.AbstractFileName;

/** The name of a file in a connection: {@code vfsc://<connection>/<path>}. There is no user, password or port. */
final class VfsFileName extends AbstractFileName {

  private final String connection;
  private final String encodedConnection;

  VfsFileName(String connection, String path, FileType type) {
    super(VfsUris.SCHEME, path, type);
    this.connection = connection;
    this.encodedConnection = VfsUris.encodeName(connection);
  }

  /** The connection's name, decoded. */
  String connection() {
    return connection;
  }

  @Override
  protected void appendRootUri(StringBuilder buffer, boolean addPassword) {
    buffer.append(VfsUris.SCHEME).append("://").append(encodedConnection);
  }

  @Override
  public FileName createName(String absPath, FileType type) {
    return new VfsFileName(connection, absPath, type);
  }
}
