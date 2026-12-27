package io.github.rmansoor.vfs.smb;

import io.github.rmansoor.vfs.VfsClient;
import io.github.rmansoor.vfs.VfsConnection;
import io.github.rmansoor.vfs.VfsEntry;
import io.github.rmansoor.vfs.VfsException;
import io.github.rmansoor.vfs.VfsPath;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.testcontainers.containers.GenericContainer;

/** The SMB server the tests run against ({@link SambaEmulator}), and what sets a test up and cleans it up. */
final class SmbTarget {

  final String host;
  final int port;
  final String user;
  final String password;
  final String share;
  /** The container, for what the tests do on the server's side (making a link). */
  final GenericContainer<?> container;

  SmbTarget(String host, int port, String user, String password, String share, GenericContainer<?> container) {
    this.host = host;
    this.port = port;
    this.user = user;
    this.password = password;
    this.share = share;
    this.container = container;
  }

  /** The share's address, {@code \\host\share}. */
  String shareAddress() {
    return "\\\\" + host + "\\" + share;
  }

  Map<String, String> settings() {
    return Map.of("port", Integer.toString(port), "username", user);
  }

  VfsConnection connection(VfsPath prefix) {
    return new VfsConnection(SmbProvider.TYPE, "kit", shareAddress(), prefix, SmbProvider.AUTH_PASSWORD, settings());
  }

  /** A client on the whole share, outside the test, for setting up and cleaning up. */
  VfsClient admin() throws VfsException {
    return new SmbProvider().open(connection(VfsPath.ROOT), Map.of("password", password));
  }

  /** A new, empty folder of the share for one test: its name. */
  String newFolder(String name) throws VfsException {
    String folder = name + "-" + UUID.randomUUID();
    try (VfsClient c = admin()) {
      c.mkdir(VfsPath.of(folder));
    }
    return folder;
  }

  /** Removes a folder and everything in it. */
  void deleteTree(String folder) throws VfsException {
    try (VfsClient c = admin()) {
      deleteTree(c, VfsPath.of(folder));
    }
  }

  private static void deleteTree(VfsClient c, VfsPath folder) throws VfsException {
    String token = null;
    do {
      var page = c.list(folder, null, 1000, token);
      List<VfsEntry> entries = page.entries();
      for (VfsEntry e : entries) {
        if (e.isFolder()) {
          deleteTree(c, e.path());
        } else {
          c.delete(e.path());
        }
      }
      token = page.nextToken();
    } while (token != null);
    c.delete(folder);
  }
}
